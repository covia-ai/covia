package covia.venue;

import covia.lattice.CoviaPath;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.did.DID;
import convex.auth.did.DIDURL;
import convex.auth.ucan.Capability;
import convex.auth.ucan.RootAuthorityPolicy;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.Hashing;
import convex.core.crypto.util.Multikey;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.cvm.Keywords;
import convex.core.data.Keyword;
import convex.core.store.MemoryStore;
import convex.lattice.LatticeHost;
import convex.core.data.Maps;
import convex.core.data.prim.CVMBool;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFileSystem;
import covia.adapter.AAdapter;
import covia.adapter.AgentAdapter;
import covia.adapter.AssetAdapter;
import covia.adapter.AuthAdapter;
import covia.adapter.UserAdapter;
import covia.adapter.ConvexAdapter;
import covia.adapter.ConnectionsAdapter;
import covia.adapter.CoviaAdapter;
import covia.adapter.GridAdapter;
import covia.adapter.HTTPAdapter;
import covia.adapter.OAuthAdapter;
import covia.adapter.JSONAdapter;
import covia.adapter.JVMAdapter;
import covia.adapter.SchemaAdapter;
import covia.adapter.LangChainAdapter;
import covia.adapter.MCPAdapter;
import covia.adapter.callable.Callable;
import covia.adapter.callable.CallableAdapter;
import covia.adapter.rule.RuleAdapter;
import covia.exception.RuleRefusedException;
import covia.adapter.token.AccessToken;
import covia.adapter.token.AccessTokens;
import covia.adapter.token.TokenAdapter;
import covia.adapter.Orchestrator;
import covia.adapter.SecretAdapter;
import covia.adapter.DLFSAdapter;
import covia.adapter.FileAdapter;
import covia.adapter.VaultAdapter;
import covia.adapter.agent.LLMAgentAdapter;
import covia.adapter.UCANAdapter;
import covia.adapter.TestAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.CoviaException;
import covia.exception.FaultException;
import covia.exception.IntegrityException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.NotFoundException;
import covia.exception.RemoteFetchException;
import covia.exception.StillStartingException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.exception.WrongScopeException;
import covia.grid.AContent;
import covia.grid.Asset;
import covia.grid.Grid;
import covia.grid.HexId;
import covia.grid.Job;
import covia.grid.Venue;
import covia.grid.auth.VenueAuth;
import covia.grid.client.VenueHTTP;
import covia.lattice.Cap;
import covia.lattice.CapabilityChecker;
import covia.lattice.CapabilityGate;
import covia.lattice.Caps;
import covia.lattice.Covia;
import covia.lattice.Namespace;
import covia.venue.api.CoviaAPI;
import covia.venue.auth.VenueAuthenticator;
import covia.venue.storage.ContentStorage;
import covia.venue.storage.FileStorage;
import covia.venue.storage.MemoryStorage;

public class Engine {

	public static final Logger log=LoggerFactory.getLogger(Engine.class);



	protected final Config config;

	/** Hosted Covia application: the single publication and persistence boundary. */
	private final CoviaApplication application;

	protected final AKeyPair keyPair;

	/** Suffix of a venue's public (anonymous) principal, {@code <venue>:public}. */
	private static final AString PUBLIC_SUFFIX = Strings.intern(":public");
	/** Separator after a DID in a resource path, {@code <did>/<path>}. */
	private static final AString PATH_SEPARATOR = Strings.intern("/");
	/** Prefix of a DID's assets after the DID, {@code <did>/a/<hash>}. */
	private static final AString ASSETS_SEGMENT = Strings.intern("/a/");
	/** Separator before a venue-managed user's name, {@code did:web:<host>:u:<name>}. */
	private static final AString MANAGED_USER_SEGMENT = Strings.intern(":u:");

	// The venue's identity, fixed by its config and key at construction
	/** The DID this venue presents: the configured {@code did}, else the key's {@code did:key}. */
	private final AString didString;
	private final DID did;
	/** {@code <did>:public}, the venue's public principal. */
	private final AString publicPrincipal;
	/** {@code <did>/}, before a path the venue owns. */
	private final AString venuePathPrefix;
	/** {@code <did>/a/}, before an asset the venue owns. */
	private final AString venueAssetPrefix;
	/** {@code <publicPrincipal>/}, before a path the public principal owns. */
	private final AString publicPathPrefix;
	/** The venue's discoverable {@code did:web} alias; null without a public hostname. */
	private final AString webDID;
	/** {@code <webDID>:public}; null without a web alias. */
	private final AString webPublicPrincipal;
	/** {@code <webDID>/a/}; null without a web alias. */
	private final AString webAssetPrefix;
	/** {@code <webDID>:u:}, before a managed user's name; null without a web alias. */
	private final AString webManagedUserPrefix;

	/**
	 * Storage instance for content associated with assets
	 */
	protected ContentStorage contentStorage;

	/**
	 * The application's state, laid out as COG-004's root lattice.
	 * Components supply merge policy; the cursor supplies atomic updates and sync.
	 */
	protected AForkableCursor<Index<Keyword,ACell>> lattice;

	/** Venue state wrapper providing typed access to assets, jobs, and child cursors */
	protected VenueState venueState;

	/** Authentication and user management */
	protected Auth auth;

	/** Authorisation / access control */
	protected AccessControl accessControl;

	/** Job lifecycle manager (submission, queries, persistence, recovery) */
	private final JobManager jobManager;
	private final RemoteJobs remoteJobs = new RemoteJobs(this);

	/** Bounded network attempts observing long-lived remote Jobs. */
	public RemoteJobs remoteJobs() { return remoteJobs; }

	/** MainVenue process control; absent for embedded and test engines. */
	private volatile VenueProcess processControl;
	/** Host-installed store maintenance seam (covia#452); null when the host installed none. */
	private volatile StoreControl storeControl;

	/**
	 * Per-venue grid scheduler. Fires any deferred grid operation at a future
	 * wall-clock time; an agent wake is one consumer (a scheduled
	 * {@code agent:trigger}). See {@code venue/docs/GRID_SCHEDULER.md}.
	 */
	private final Scheduler gridScheduler;
	/** The live agent tap (#394): run-loop, cycle, inference, tool and status
	 *  events for every agent hosted here. */
	private final AgentEvents agentEvents = new AgentEvents(this);
	/** Guards an embedding host registers on agents' tool calls. */
	private final ToolGuards toolGuards = new ToolGuards();

	/**
	 * Map of named adapters that can handle different types of operations or resources
	 */
	protected final ConcurrentHashMap<String, AAdapter> adapters = new ConcurrentHashMap<>();
	/** Active adapter precedence, oldest to newest. Later registrations win catalog paths. */
	private final java.util.LinkedHashSet<String> adapterRegistrationOrder = new java.util.LinkedHashSet<>();

	/**
	 * Adapters that are registered but <em>disabled</em> — parked at boot by
	 * {@code adapters.<name>.enabled: false}, parked failed when they refuse
	 * their settings or cannot install ({@link #adapterFailure}), or retracted
	 * at runtime via {@link #disableAdapter}. Not dispatchable and absent from
	 * {@code v/info/adapters}; durable catalog metadata may remain and is
	 * overwritten on a later registration.
	 */
	private final ConcurrentHashMap<String, AAdapter> disabledAdapters = new ConcurrentHashMap<>();

	/**
	 * Runtime adapter configuration overrides ({@code v/ops/venue/adapter/configure}),
	 * overlaid on the static {@code adapters.<name>} config by
	 * {@link #adapterConfig(String)}. Not persisted: config is authoritative
	 * again after a restart.
	 */
	private final ConcurrentHashMap<String, AMap<AString, ACell>> runtimeAdapterConfig = new ConcurrentHashMap<>();

	/**
	 * Venue modules loaded into this engine (see {@link Modules}), in load
	 * order. Classloaders are closed on unload or {@link #close()}.
	 */
	private final java.util.LinkedHashMap<String, Modules.LoadedModule> modules = new java.util.LinkedHashMap<>();

	/**
	 * Set once the venue catalog and {@code v/info} snapshot have been
	 * published (see {@link #materialiseBootstrapState()}). Before that,
	 * registrations accumulate for the bulk bootstrap write; after it, every
	 * registration change is published incrementally.
	 */
	private volatile boolean catalogPublished = false;

	/**
	 * Adapters registered while the venue starts whose writes wait for the
	 * catalog's first publication ({@link #materialiseBootstrapState()}), in
	 * registration order, so the start writes every adapter's assets and the
	 * catalog in one transaction. Null outside a start, when each registration
	 * writes its own. Guarded by the engine monitor.
	 */
	private java.util.List<AAdapter> unwritten;

	/**
	 * Monotonic version of the active adapter set — bumped on every activate,
	 * disable and remove. Cheap staleness signal for consumers that snapshot
	 * the adapter set (e.g. the MCP tool registry) without a listener
	 * mechanism.
	 */
	private final java.util.concurrent.atomic.AtomicLong adapterRegistryVersion = new java.util.concurrent.atomic.AtomicLong();

	/**
	 * Adapters the venue itself commonly dereferences by name (Engine, API
	 * surfaces, server wiring, or other adapters via {@code getAdapter}). This
	 * marker is informational; venue-authorised configuration and module loads
	 * may still replace, disable or remove them.
	 */
	public static final java.util.Set<String> KERNEL_ADAPTERS = java.util.Set.of(
		"covia", "agent", "dlfs", "hitl", "http", "file", "grid", "venue");

	/** Explicit lifecycle: construction is inert; start/close own active resources. */
	private enum Lifecycle {
		NEW, STARTING, PREPARED, STARTED, FAILED, CLOSING, CLOSED;

		/** Close began or startup failed: the venue takes on no more work. */
		boolean closing() {
			return this == CLOSING || this == CLOSED || this == FAILED;
		}
	}
	/**
	 * Read once per decision: a failed engine passes through CLOSING again when
	 * it is closed, so separate reads can each see a different state.
	 */
	private volatile Lifecycle lifecycle = Lifecycle.NEW;
	private boolean launchClaimed;
	private boolean launchInProgress;
	/** Ends the launch's wait for its hook when the launch is cancelled or the engine closes. */
	private final CompletableFuture<Void> launchCancelled = new CompletableFuture<>();
	/** The readiness future of {@link #launchAsync}, null for a launch on the caller's thread. */
	private volatile CompletableFuture<Engine> launchReady;
	public static final String LAUNCH_ALREADY_CLAIMED = "Engine launch requires a new or prepared engine and may be called only once";
	public static final String START_DURING_LAUNCH = "Engine activation is owned by the in-progress launch";

	/**
	 * Assembles the inert runtime of a venue mounted in {@code application}: only
	 * {@link CoviaApplication#mount} builds one. Call launch() for a complete
	 * venue, or start() for a manually assembled runtime. Closing the engine
	 * unmounts its venue; close it before its host and store.
	 */
	Engine(Config config, CoviaApplication application, AKeyPair keyPair) {
		this.config = java.util.Objects.requireNonNull(config, "config");
		this.application = java.util.Objects.requireNonNull(application, "application");
		this.keyPair = java.util.Objects.requireNonNull(keyPair, "keyPair");
		AString declared = config.getDID();
		this.didString = (declared != null) ? declared : DID.forKey(keyPair.getAccountKey());
		this.did = DID.fromString(didString.toString());
		this.publicPrincipal = didString.append(PUBLIC_SUFFIX);
		this.venuePathPrefix = didString.append(PATH_SEPARATOR);
		this.venueAssetPrefix = didString.append(ASSETS_SEGMENT);
		this.publicPathPrefix = publicPrincipal.append(PATH_SEPARATOR);
		this.webDID = config.getWebDID();
		this.webPublicPrincipal = (webDID == null) ? null : webDID.append(PUBLIC_SUFFIX);
		this.webAssetPrefix = (webDID == null) ? null : webDID.append(ASSETS_SEGMENT);
		this.webManagedUserPrefix = (webDID == null) ? null : webDID.append(MANAGED_USER_SEGMENT);
		validateDeclaredIdentity();
		this.lattice = application.cursor();
		this.jobManager = new JobManager(this);
		this.gridScheduler = new Scheduler(this);
		this.venueProofs = new covia.venue.auth.VenueProofs(this);
	}

	/**
	 * Activates a manually assembled engine and all resources it owns.
	 * This low-level method does not install adapters, publish the catalogue,
	 * provision configured secrets or recover Jobs. Production embedders normally
	 * need {@link #launch(Function)}, which performs those steps before activation.
	 *
	 * <p>Construction is deliberately inert so callers retain an Engine
	 * reference before any storage or threads are started. Startup is
	 * all-or-nothing: a failure closes every resource acquired so far in the
	 * reverse of startup order, then rethrows the original failure. An
	 * adapter whose start fails is not a startup failure: it stays enabled but
	 * failed ({@link #adapterFailure}) and the venue runs without it.</p>
	 *
	 * @return this engine
	 * @throws IOException if content storage cannot be initialised
	 */
	public synchronized Engine start() throws IOException {
		if (launchInProgress) throw new IllegalStateException(START_DURING_LAUNCH);
		if (lifecycle == Lifecycle.STARTED) return this;
		prepare();
		// Registrations a prepared launch left waiting are written before any adapter starts
		if (unwritten != null) writeBatch(false);
		return activate();
	}

	private synchronized Engine activate() {
		if (lifecycle != Lifecycle.PREPARED) {
			throw new IllegalStateException("Engine cannot activate from state " + lifecycle);
		}
		lifecycle = Lifecycle.STARTING;
		try {
			resumeCoreUserDeletions();
			// Reconcile wake handles before the scheduler takes part in updates. Hosts
			// prepare the catalog and recover Jobs before activating this engine.
			rebuildSchedulerFromLattice();
			// An adapter that fails to start stays enabled but failed; the
			// venue runs without it (docs/ADAPTERS.md, Lifecycle).
			for (String name : getAdapterNamesInRegistrationOrder()) {
				AAdapter adapter = adapters.get(name);
				if (adapter != null) startAdapter(adapter);
			}
			gridScheduler.start();
			lifecycle = Lifecycle.STARTED;
			return this;
		} catch (RuntimeException | Error failure) {
			// Complete launch may already have recovered live Jobs. Its outer
			// cleanup suspends those outside the Engine monitor before closing adapters.
			if (launchInProgress) throw failure;
			lifecycle = Lifecycle.FAILED;
			closeStartedResources(false, failure);
			throw failure;
		}
	}

	/**
	 * Launches a complete embedded venue without HTTP or an application setup hook.
	 * See {@link #launch(Function)} for ordering, ownership and failure semantics.
	 * @return this engine, ready for use
	 * @throws IOException if content storage cannot be initialised
	 */
	public Engine launch() throws IOException {
		return launch(null);
	}

	/**
	 * Launches a complete venue over this engine's existing application/cursor,
	 * without creating a host, store or HTTP listener. May be called once on a
	 * new or prepared engine; calling {@link #start()} first is an error.
	 *
	 * <ol>
	 * <li>Prepare storage and users; install built-in and configured module adapters.</li>
	 * <li>Publish the installed catalogue, provision configured secrets and seed MCP servers.</li>
	 * <li>Invoke {@code beforeStart} and await its returned stage.</li>
	 * <li>Recover durable Jobs, reconcile queued agent work and re-arm HITL expiries.</li>
	 * <li>Activate adapter workers and the scheduler, then return.</li>
	 * </ol>
	 *
	 * <p>The hook must bind application backends, register all application adapters,
	 * and finish any state/secret migrations required by recovered work. Return a
	 * non-null stage covering <em>all</em> asynchronous setup. Installed operations
	 * are available, including adapters registered or replaced in the hook. Jobs
	 * explicitly invoked by the hook execute immediately; await their results when
	 * subsequent setup or recovered work depends on them. Do not start workers,
	 * recover work, publish the catalogue or call start/launch from the hook.
	 * Do not wait for work that requires a running worker or scheduler. Inbound
	 * adapter workers and scheduled operations remain paused. Configured
	 * secrets and available configured MCP tools are in place before the hook.</p>
	 *
	 * <p>Recovered work may execute after the hook completes, before this method
	 * returns. Prerequisites therefore belong in the hook, not after launch or in
	 * a readiness-future continuation. The hook may replace installed defaults.
	 * A null hook means no application setup.</p>
	 *
	 * <p>Configured-secret provisioning and MCP seeding retain their existing
	 * best-effort policies; readiness does not guarantee every external MCP
	 * server is reachable. See {@link #provisionConfiguredSecrets()} and
	 * {@link #seedMcpServers()}.</p>
	 *
	 * <p>Failure releases engine-owned resources and makes this engine unusable;
	 * create a new engine to retry. Durable writes and external hook effects are
	 * not rolled back. The caller owns and must clean up its hook tasks, backend,
	 * application, host and store. Close this engine before closing its host/store,
	 * both after success and when unwinding a failed launch.</p>
	 *
	 * @param beforeStart asynchronous application assembly, or null
	 * @return this engine after recovery and activation
	 * @throws IOException if content storage cannot be initialised
	 * @throws IllegalStateException if launch was already claimed or the engine is active/closed
	 * @throws CompletionException if the hook fails with a checked exception
	 */
	public Engine launch(Function<Engine, ? extends CompletionStage<?>> beforeStart) throws IOException {
		claimLaunch();
		return launchInternal(beforeStart);
	}

	/**
	 * As {@link #launchAsync(Function)} with no application setup hook.
	 * @return readiness future for this engine
	 */
	public CompletableFuture<Engine> launchAsync() {
		return launchAsync(null);
	}

	/**
	 * Performs {@link #launch(Function)} on a virtual thread. The future completes
	 * only after recovery and activation; continuations run after readiness and
	 * cannot supply prerequisites for recovered work. Lifecycle validation occurs
	 * on the calling thread, before startup is scheduled.
	 *
	 * <p>Cancelling the future requests cleanup at startup phase boundaries,
	 * including while awaiting the hook, without interrupting store I/O. The
	 * cancelled future is not a cleanup-completion signal. The caller's hook
	 * stage is not cancelled: the caller must stop its tasks and prevent late
	 * writes to a closed engine. Work already recovered or started is not undone.
	 * The engine never closes the caller's host or store.</p>
	 *
	 * @param beforeStart application setup hook with the requirements of {@link #launch(Function)}
	 * @return readiness future, exceptionally completed on startup failure
	 * @throws IllegalStateException if launch was already claimed or the engine is active/closed
	 */
	public CompletableFuture<Engine> launchAsync(Function<Engine, ? extends CompletionStage<?>> beforeStart) {
		claimLaunch();
		CompletableFuture<Engine> ready = new CompletableFuture<>();
		launchReady = ready;
		ready.whenComplete((engine, failure) -> {
			if (ready.isCancelled()) launchCancelled.completeExceptionally(new CancellationException());
		});
		Thread.ofVirtual().name("engine-startup").start(() -> {
			try {
				Engine engine = launchInternal(beforeStart);
				if (!ready.complete(engine)) engine.close();
			} catch (Throwable failure) {
				ready.completeExceptionally(failure);
			}
		});
		return ready;
	}

	private synchronized void claimLaunch() {
		if (launchClaimed || (lifecycle != Lifecycle.NEW && lifecycle != Lifecycle.PREPARED)) {
			throw new IllegalStateException(LAUNCH_ALREADY_CLAIMED);
		}
		launchClaimed = true;
		launchInProgress = true;
	}

	/**
	 * Reads the readiness future itself: {@link #launchCancelled} follows it in a
	 * callback, which a thread waiting on the future may still be running when
	 * {@code cancel} returns to its caller.
	 */
	private void checkLaunchCancellation() {
		CompletableFuture<Engine> ready = launchReady;
		if (launchCancelled.isDone() || (ready != null && ready.isCancelled())) throw new CancellationException();
	}

	private Engine launchInternal(Function<Engine, ? extends CompletionStage<?>> beforeStart) throws IOException {
		java.util.List<Modules.Discovered> modules = java.util.List.of();
		boolean modulesHandedOver = false;
		try {
			checkLaunchCancellation();
			java.util.List<AAdapter> builtIns;
			synchronized (this) {
				builtIns = launchBuiltIns;
				if (launchModules != null) modules = launchModules;
				launchBuiltIns = null;
				launchModules = null;
				// Every registration up to the catalog's publication is written with it
				openBatch();
			}
			if (builtIns == null) {
				// Collect the start-up adapters first, so their state migrates in the
				// venue's start-up transaction.
				modules = Modules.discoverModules(config);
				builtIns = builtInAdapters(modules);
			}
			// A no-op after prepareLaunch; after plain prepare, these adapters
			// migrate one by one as they register.
			prepare(startupAdapters(builtIns, modules));
			registerBuiltIns(this, builtIns);
			modulesHandedOver = true;
			Modules.registerModules(this, modules);
			materialiseBootstrapState();
			provisionConfiguredSecrets();
			seedMcpServers();
			checkLaunchCancellation();
			if (beforeStart != null) {
				CompletableFuture<?> hook = java.util.Objects.requireNonNull(
					beforeStart.apply(this), "beforeStart stage").toCompletableFuture();
				try {
					CompletableFuture.anyOf(hook, launchCancelled).get();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new CompletionException(e);
				} catch (ExecutionException e) {
					Throwable cause = e.getCause();
					if (cause instanceof RuntimeException failure) throw failure;
					if (cause instanceof Error failure) throw failure;
					throw new CompletionException(cause);
				}
			}
			checkLaunchCancellation();
			new covia.venue.auth.AuthMethods(this).validate();
			venueProofs.validate();
			jobs().recoverJobs();
			// The agent adapter recovers its agents whether or not it starts; a started one wakes them
			if (getInstalledAdapter("agent") instanceof AgentAdapter agents) {
				if (hasAdapter("agent")) agents.wakeAgentsWithWork();
				else agents.recoverAgents();
			}
			checkLaunchCancellation();
			return activate();
		} catch (IOException | RuntimeException | Error failure) {
			boolean interrupted = Thread.interrupted();
			try {
				boolean cleanup;
				synchronized (this) {
					cleanup = !lifecycle.closing();
					if (cleanup) lifecycle = Lifecycle.CLOSING;
				}
				if (cleanup) {
					try {
						jobManager.shutdown(0);
					} catch (RuntimeException | Error shutdownFailure) {
						failure.addSuppressed(shutdownFailure);
					}
					synchronized (this) {
						closeStartedResources(false, failure);
						lifecycle = Lifecycle.FAILED;
					}
				}
			} finally {
				if (interrupted) Thread.currentThread().interrupt();
			}
			// Modules discovered but never handed to the engine still hold open loaders.
			if (!modulesHandedOver) Modules.close(modules, failure);
			throw failure;
		} finally {
			synchronized (this) { launchInProgress = false; }
		}
	}

	/**
	 * Restores state and opens storage without firing schedules or starting
	 * adapter-owned workers. This is a low-level assembly seam; prefer
	 * {@link #launch(Function)} for the complete shared startup sequence.
	 * Preparation does not install adapters or recover work. Closing a prepared
	 * engine releases all engine-owned resources.
	 *
	 * @return this engine
	 * @throws IOException if content storage cannot be initialised
	 */
	public synchronized Engine prepare() throws IOException {
		return prepare(java.util.List.of());
	}

	/** Built-in adapters and opened modules collected by {@link #prepareLaunch()}, for launch to register. */
	private java.util.List<AAdapter> launchBuiltIns;
	private java.util.List<Modules.Discovered> launchModules;

	/**
	 * As {@link #prepare()}, for a host that prepares before calling
	 * {@link #launch(Function)}, as {@code VenueServer} does. Collects the
	 * built-in adapters and opens the configured modules now, so their state
	 * migrates with the venue's own in the start-up transaction; launch then
	 * registers those same adapters.
	 *
	 * @return this engine
	 * @throws IOException if content storage cannot be initialised
	 * @throws UnsupportedVersionException if the venue, or a start-up adapter's
	 *         stored state, is at a newer version than this build; nothing is written
	 */
	public synchronized Engine prepareLaunch() throws IOException {
		if (lifecycle != Lifecycle.NEW) return prepare();
		java.util.List<Modules.Discovered> modules = Modules.discoverModules(config);
		java.util.List<AAdapter> builtIns = builtInAdapters(modules);
		// Registrations from here to launch are written with the catalog
		openBatch();
		try {
			prepare(startupAdapters(builtIns, modules));
		} catch (IOException | RuntimeException | Error failure) {
			Modules.close(modules, failure);
			throw failure;
		}
		launchBuiltIns = builtIns;
		launchModules = modules;
		return this;
	}

	/** Start-up adapters in registration order: built-ins, then each module's. */
	private static java.util.List<AAdapter> startupAdapters(java.util.List<AAdapter> builtIns,
			java.util.List<Modules.Discovered> modules) {
		java.util.List<AAdapter> startup = new java.util.ArrayList<>(builtIns);
		for (Modules.Discovered module : modules) startup.addAll(module.adapters());
		return startup;
	}

	/**
	 * As {@link #prepare()}, also migrating the state of adapters that will
	 * register as the venue starts. Their steps run after the venue's own, in
	 * the one transaction that opens the venue, so a refusal or failing step
	 * leaves the store exactly as it was. Register the same instances afterwards.
	 *
	 * @param startup adapters to register once prepared, in registration order
	 */
	synchronized Engine prepare(java.util.List<AAdapter> startup) throws IOException {
		if (lifecycle == Lifecycle.PREPARED || lifecycle == Lifecycle.STARTED) return this;
		if (lifecycle != Lifecycle.NEW) {
			throw new IllegalStateException("Engine cannot start from state " + lifecycle);
		}
		lifecycle = Lifecycle.STARTING;
		try {
			// Authentication also serves manually assembled engines without a
			// public operation catalogue. Its availability follows normal lifecycle.
			AuthAdapter auth = new AuthAdapter();
			java.util.List<AAdapter> migrating = new java.util.ArrayList<>();
			migrating.add(auth);
			migrating.addAll(startup);
			initialiseFromCursor(migrating);

			this.contentStorage = createStorage();
			this.contentStorage.initialise();
			log.info("Venue time zone: {} ({})", timeZone().getId(),
				config.isTimeZoneConfigured() ? "configured" : "the host's");

			bootstrapUsers();
			registerAdapter(auth);
			lifecycle = Lifecycle.PREPARED;
			return this;
		} catch (IOException | RuntimeException | Error failure) {
			lifecycle = Lifecycle.FAILED;
			closeStartedResources(false, failure);
			throw failure;
		}
	}

	private void bootstrapUsers() {
		// The venue is also a user, providing its /v/ virtual namespace.
		this.venueState.users().ensure(getDIDString());
		// :public is one framework-owned shared principal, not a visitor account.
		if (this.config.isPublicAccess()) {
			this.venueState.users().ensure(publicPrincipal);
		}
		// Admit venue-managed login identities created by the older split store.
		AMap<AString, AMap<AString, ACell>> knownUsers = auth.getUsers();
		if (knownUsers != null) {
			for (var entry : knownUsers.entrySet()) {
				AString did = RT.ensureString(entry.getValue().get(Fields.DID));
				if (did != null && !venueState.users().isDeleted(did)) this.venueState.users().ensure(did);
			}
		}
		bootstrapConfiguredNamedUsers();
	}

	/**
	 * First-use provisioning for operator-declared named users. Configuration is
	 * deliberately bootstrap-only: once a user has any authenticator history,
	 * later startup never adds, revokes or reactivates keys.
	 */
	private void bootstrapConfiguredNamedUsers() {
		AMap<AString, ACell> configured = config.getUserBootstrapConfig();
		if (configured == null || configured.isEmpty()) return;

		// Validate the complete declaration before writing anything.
		java.util.HashSet<AString> declaredKeys = new java.util.HashSet<>();
		for (var entry : configured.entrySet()) {
			AString id = entry.getKey();
			AString did = managedUserDID(id); // validates username + hostname
			if (venueState.users().isDeleted(did) || auth.getUser(did) != null) continue; // erased key history is not first use
			AMap<AString, ACell> existingUser = auth.getUser(id);
			if (existingUser != null
					&& !did.equals(RT.ensureString(existingUser.get(Fields.DID)))) {
				throw new ConfigurationException("Named user " + id
					+ " is already bound to a different DID");
			}
			AMap<AString, ACell> spec = RT.ensureMap(entry.getValue());
			AVector<ACell> keys = (spec != null)
				? RT.ensureVector(spec.get(Fields.AUTHENTICATION_KEYS)) : null;
			if (keys == null || keys.isEmpty()) {
				throw new ConfigurationException("users.bootstrap." + id
					+ " requires a non-empty authenticationKeys array");
			}
			for (long i = 0; i < keys.count(); i++) {
				AString key = RT.ensureString(keys.get(i));
				try {
					ManagedUsers.requireValidAuthenticationKey(key);
				} catch (IllegalArgumentException e) {
					throw new ConfigurationException(e.getMessage(), e);
				}
				if (!declaredKeys.add(key)) {
					throw new ConfigurationException(
						"One authentication key cannot bootstrap two named users");
				}
				AMap<AString, AMap<AString, ACell>> known = auth.getUsers();
				if (known != null) {
					for (var other : known.entrySet()) {
						if (other.getKey().equals(id)) continue;
						AMap<AString, ACell> otherKeys = RT.ensureMap(
							other.getValue().get(Fields.AUTHENTICATION_KEYS));
						if (otherKeys != null && otherKeys.containsKey(key)) {
							throw new ConfigurationException(
								Auth.KEY_ALREADY_BOUND
								+ other.getKey());
						}
					}
				}
			}
			// Make the exact DID computation part of validation, even though the
			// value is recomputed below after the all-or-nothing validation pass.
			if (did == null) throw new IllegalStateException("Managed user DID unavailable");
		}

		for (var entry : configured.entrySet()) {
			AString id = entry.getKey();
			AString did = managedUserDID(id);
			if (venueState.users().isDeleted(did) || auth.getUser(did) != null) continue;
			AMap<AString, ACell> spec = RT.ensureMap(entry.getValue());
			AVector<ACell> keys =
				RT.ensureVector(spec.get(Fields.AUTHENTICATION_KEYS));
			venueState.users().ensure(did);
			auth.ensureManagedUser(id, did);
			auth.installFirstAuthenticationKeys(id, keys, getDIDString());
		}
	}

	/**
	 * Creates the appropriate storage instance based on configuration.
	 *
	 * <p>Reads the "storage" config entry to determine storage type:
	 * <ul>
	 *   <li>"lattice" - The venue's own {@link ContentStore} (default)</li>
	 *   <li>"memory" - Uses simple in-memory storage</li>
	 *   <li>"file" - Uses FileStorage with configured path</li>
	 *   <li>"dlfs" - Uses FileStorage backed by local DLFS filesystem</li>
	 * </ul>
	 *
	 * @return Configured storage instance
	 */
	protected ContentStorage createStorage() {
		AString storageType = config.getStorageType();
		String storagePath = config.getStoragePath();

		log.info("Configuring storage type: {}", storageType);

		if (Config.STORAGE_TYPE_MEMORY.equals(storageType)) {
			return new MemoryStorage();
		} else if (Config.STORAGE_TYPE_FILE.equals(storageType)) {
			if (storagePath == null || storagePath.isEmpty()) {
				throw new ConfigurationException("File storage requires 'path' configuration");
			}
			Path path = Paths.get(storagePath);
			if (!Files.exists(path)) {
				try {
					Files.createDirectories(path);
				} catch (IOException e) {
					throw new ConfigurationException("Failed to create storage directory: " + storagePath, e);
				}
			}
			log.info("Using file storage at: {}", storagePath);
			return new FileStorage(path);
		} else if (Config.STORAGE_TYPE_DLFS.equals(storageType)) {
			// TODO: DLFS replication - integrate with venue lattice for cross-venue sync
			// Currently uses a local in-memory DLFS filesystem
			try {
				DLFileSystem dlfs = DLFS.createLocal();
				Path dlfsStorageDir = Files.createDirectory(dlfs.getRoot().resolve("content"));
				log.info("Using DLFS storage (local)");
				return new FileStorage(dlfsStorageDir);
			} catch (IOException e) {
				throw new IllegalStateException("Failed to create DLFS storage", e);
			}
		} else {
			// Default to lattice storage
			if (!Config.STORAGE_TYPE_LATTICE.equals(storageType)) {
				log.warn("Unknown storage type '{}', defaulting to lattice", storageType);
			}
			return venueState.contents();
		}
	}

	/**
	 * Initialises venue state wrapper and components from the lattice cursor.
	 * Ensures the venue entry exists at [:grid :venues &lt;accountKey&gt; :value].
	 * Venues are keyed by AccountKey in OwnerLattice; the DID is stored inside venue state.
	 *
	 * <p>This state is the application's one working copy of the venue. A
	 * successful component mutation therefore updates the venue's authoritative
	 * in-memory state immediately. Components may still create a short-lived
	 * {@link VenueState#transact} when a bounded group of writes must commit or be
	 * discarded together.</p>
	 *
	 * @param adapters adapters starting with the venue, whose state migrates in
	 *        the same transaction as the venue's own steps
	 */
	protected void initialiseFromCursor(java.util.List<AAdapter> adapters) {
		// Identity guard (#208): booting an existing store with the wrong key
		// would not fail — venues are keyed by AccountKey, so it would silently
		// create a fresh empty venue entry alongside the real one, orphaning all
		// existing data ("where did my agents go?"). A venue without a key that
		// can sign for its own persisted state is broken; fail before writing.
		requireKeyMatchesStore();

		// The Engine works on the application's copy of its venue: edits stay
		// unsigned until publication signs the record (publishApplicationRoot).
		VenueState connected = application.venue(getAccountKey());
		boolean existing = connected.get() != null;
		long venueBefore = connected.version();
		java.util.Map<String, Long> adaptersBefore = connected.adapterVersions();
		// Version validation and every start-up migration, the venue's and its
		// adapters', precede every bootstrap write and worker, in one transaction.
		java.util.List<VenueState.AdapterMigration> migrations = migrationsOf(adapters);
		connected.initialise(getDIDString(), SecretStore.keys(getKeyPair()), migrations);
		// Say what the start moved, once it has committed: an existing store's
		// version, and each adapter state brought to a newer one
		if (existing) {
			long venueAfter = connected.version();
			if (venueAfter != venueBefore) log.info("Venue store migrated from version {} to {}", venueBefore, venueAfter);
			for (VenueState.AdapterMigration migration : migrations) {
				long before = adaptersBefore.getOrDefault(migration.name(), 0L);
				long after = connected.adapterVersion(migration.name());
				if (after != before) log.info("Adapter '{}' state migrated from version {} to {}", migration.name(), before, after);
			}
		}
		migratedAtStart.addAll(adapters);
		this.venueState = connected;

		this.auth = new Auth(this);
		this.accessControl = new AccessControl(this);
	}

	/**
	 * Fails startup when the store already contains venue state but none of it
	 * belongs to this engine's key (#208). A fresh store (no venues) and a
	 * normal restart (our AccountKey present) both pass; other venues' entries
	 * alongside ours are fine. The error names the identities found so the
	 * operator can point {@code seed}/{@code keystore} at the right key.
	 *
	 * <p>Note: today a local store only ever holds the venue's own entry;
	 * if lattice-level federation ever replicates peer venue entries into
	 * {@code :venues}, a first boot on a pre-replicated store would need this
	 * check refined (our-entry-absent would no longer imply a wrong key).</p>
	 */
	private void requireKeyMatchesStore() {
		var venues = application.venues();
		var vs = venues.cursor().getOrDefault(null);
		if (vs == null || vs.isEmpty()) return;                                  // fresh store
		if (venues.get(getAccountKey()) != null) return;                         // normal restart

		StringBuilder sb = new StringBuilder();
		for (long i = 0; i < vs.count(); i++) {
			var e = vs.entryAt(i);
			if (i > 0) sb.append(", ");
			ACell did = RT.getIn(e.getValue(), Keywords.VALUE, Covia.DID);
			sb.append(did != null ? did : "key " + e.getKey());
		}
		throw new ConfigurationException(
			"Venue key mismatch: this store already holds venue state for [" + sb
			+ "] but the configured key gives " + getDIDString()
			+ ". Starting anyway would create a fresh empty venue and orphan the existing"
			+ " data. Configure the owning key via 'seed' or 'keystore' (or point 'store'"
			+ " at a different file).");
	}

	/**
	 * Publishes the Engine's venue state through the hosted application
	 * boundary, signing the venue's record. This is a publication hint, not a
	 * transaction commit: successful mutations are already present in the
	 * venue's working copy.
	 *
	 * <p>Retained for request-boundary publication by VenueServer and embedded
	 * venue routes carrying {@code VenueRouteFeature.LATTICE_SYNC}. Physical
	 * durability remains the responsibility of {@link #flush()} and of the
	 * flush worker run by whoever opened the host.</p>
	 */
	public void syncState() {
		Lifecycle state = lifecycle;
		if (state.closing()) {
			// A request unwinding across shutdown must not write to a closing store;
			// close() has taken (or will take) the final flush.
			log.debug("syncState skipped: engine is {}", state);
			return;
		}
		publishApplicationRoot();
	}

	/**
	 * Publishes the application through its caller-owned host: the application
	 * signs the venue's working copy into its record, the host publishes, and
	 * the copy is persisted through the host ({@link CoviaApplication#publish}).
	 */
	private void publishApplicationRoot() {
		application.publish();
	}

	// ========================================================================
	// Persistence — see venue/docs/PERSISTENCE.md
	// ========================================================================

	/** What a flush says of a caller that holds the engine's monitor. */
	static final String FLUSH_IN_MONITOR = "Flush called while holding the engine's monitor";

	/**
	 * Publishes the complete hosted root and invokes the host store's physical
	 * durability barrier.
	 *
	 * <p>Use sparingly — most writes don't need this. Whoever opened the host
	 * runs its sync and flush workers ({@code VenueServer} every
	 * {@link covia.venue.server.VenueServer#SYNC_INTERVAL} and
	 * {@link covia.venue.server.VenueServer#FLUSH_INTERVAL}), which bound what a
	 * process crash and a machine crash lose (on Etch v3, see PERSISTENCE.md).
	 * Commit state in transactions; call {@code flush()} where Covia promises
	 * durability to someone outside: before acknowledging (an accepted job
	 * handle, a webhook receipt, a login) and before an external effect that
	 * must not be repeated after a crash. Each call does its own fsync.</p>
	 *
	 * <p>Never call it inside {@code synchronized}. It waits for the host's
	 * lock, and on Java 21 to 23 a virtual thread that waits while it holds a
	 * monitor keeps its carrier thread. A few of those leave the thread that has
	 * the lock nothing to run on, and the venue stops for good. With Java
	 * assertions on, as in tests, a caller that holds the engine's own monitor
	 * is refused.</p>
	 */
	public void flush() {
		assert !Thread.holdsLock(this) : FLUSH_IN_MONITOR;
		flushNow();
	}

	/** The flush itself, for the engine's own start, close and adapter registration, which hold its monitor. */
	private void flushNow() {
		try {
			publishApplicationRoot();
			flushStore();
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException("flush failed", e);
		}
	}

	private void flushStore() throws IOException {
		application.host().flush();
	}

	/**
	 * Runs a final flush, releases engine resources and unmounts the venue from
	 * its application, leaving the host and its store open. After close, the
	 * engine cannot be used; mount the venue again for a new one.
	 *
	 * <p>Must be called BEFORE {@code nodeServer.close()} so final publication
	 * and durability complete while the host is still available.
	 * {@code VenueServer.close()} handles this ordering.</p>
	 *
	 * <p>In-flight jobs first get {@code shutdown.graceMs} to finish, then
	 * their adapters suspend them ({@link covia.adapter.AAdapter#suspendJob});
	 * see {@link JobManager#shutdown}. Requests already sent to remote venues
	 * may run until the same window ends ({@link RemoteJobs#close(long)}).</p>
	 *
	 * <p>Idempotent — calling close more than once is safe.</p>
	 */
	public void close() {
		boolean flush;
		synchronized (this) {
			if (lifecycle == Lifecycle.CLOSED || lifecycle == Lifecycle.CLOSING) return;
			flush = lifecycle == Lifecycle.STARTED || lifecycle == Lifecycle.PREPARED;
			lifecycle = Lifecycle.CLOSING;
			if (launchInProgress) launchCancelled.completeExceptionally(new CancellationException());
		}
		// Jobs first, outside the engine monitor: work finishing inside the
		// grace window may need engine services that synchronise on it. So may
		// a request already sent to a remote venue, which may run until the
		// same window ends.
		long graceEnds = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.getShutdownGraceMs());
		if (flush) jobManager.shutdown(config.getShutdownGraceMs());
		remoteJobs.close(graceEnds);
		synchronized (this) {
			closeStartedResources(flush, null);
			lifecycle = Lifecycle.CLOSED;
		}
		// The venue leaves its application, which signs its working copy.
		application.unmounted(this);
	}

	/** Releases resources in the reverse of {@link #start()} acquisition order. */
	private void closeStartedResources(boolean flush, Throwable startupFailure) {
		jobManager.closeAdmission();
		// Already closed outside the monitor by close(); this covers a failed start
		remoteJobs.close();

		// Release adapter-owned native/session resources before module classloaders.
		for (AAdapter adapter : adapters.values()) {
			if (!(adapter instanceof AutoCloseable closeable)) continue;
			try {
				closeable.close();
			} catch (Exception e) {
				recordCloseFailure(startupFailure,
					"Failed to close adapter " + adapter.getName(), e);
			}
		}
		// Disabled adapters may still hold resources acquired at install time.
		for (AAdapter adapter : disabledAdapters.values()) {
			if (!(adapter instanceof AutoCloseable closeable)) continue;
			try {
				closeable.close();
			} catch (Exception e) {
				recordCloseFailure(startupFailure,
					"Failed to close disabled adapter " + adapter.getName(), e);
			}
		}
		// Module loaders are installed after core Engine startup, so release
		// their classloaders before unwinding the core resources.
		java.util.List<Modules.LoadedModule> loaded = new java.util.ArrayList<>(modules.values());
		for (int i = loaded.size() - 1; i >= 0; i--) {
			try {
				loaded.get(i).loader().close();
			} catch (Exception e) {
				recordCloseFailure(startupFailure, "Failed to close module classloader", e);
			}
		}
		modules.clear();
		// Modules opened by prepareLaunch that launch never registered.
		if (launchModules != null) {
			for (Modules.Discovered module : launchModules) {
				try {
					module.loader().close();
				} catch (Exception e) {
					recordCloseFailure(startupFailure, "Failed to close module classloader", e);
				}
			}
			launchModules = null;
			launchBuiltIns = null;
		}

		// Stop timers before the final durability barrier so no new jobs or
		// lattice writes can race with that barrier.
		try {
			gridScheduler.shutdown();
		} catch (RuntimeException e) {
			recordCloseFailure(startupFailure, "Failed to stop scheduler", e);
		}

		if (flush && venueState != null) {
			try {
				flushNow();
			} catch (RuntimeException e) {
				recordCloseFailure(startupFailure, "Final persistence flush failed during close", e);
			}
		}

		ContentStorage storage = contentStorage;
		contentStorage = null;
		if (storage != null) {
			try {
				storage.close();
			} catch (RuntimeException e) {
				recordCloseFailure(startupFailure, "Failed to close content storage", e);
			}
		}
	}

	private static void recordCloseFailure(Throwable startupFailure, String message, Throwable failure) {
		if (startupFailure != null) {
			startupFailure.addSuppressed(failure);
		} else {
			log.warn(message, failure);
		}
	}

	/** True only after start completed successfully and before close began. */
	public boolean isStarted() {
		return lifecycle == Lifecycle.STARTED;
	}

	/** True once close began or startup failed: the venue must not take on work. */
	public boolean isClosing() {
		return lifecycle.closing();
	}

	/**
	 * Stops this venue after a failure it cannot carry on from, unless it is
	 * already stopping. The standalone process that manages it closes every venue
	 * it runs and exits with {@link VenueProcess#EX_SOFTWARE}; without one, the
	 * engine closes, which unmounts the venue. Runs on a thread of its own, so a
	 * caller in the host's sync worker is not held by the close, which publishes
	 * and flushes.
	 */
	void stopFatally() {
		if (lifecycle.closing()) return;
		VenueProcess control = processControl;
		Thread.ofVirtual().name("venue-fatal-stop").start(() -> {
			if (control != null) control.exitFatally(VenueProcess.EX_SOFTWARE);
			else close();
		});
	}

	/** Installs process control before MainVenue publishes restart authority. */
	void setProcessControl(VenueProcess processControl) {
		if (this.processControl != null && this.processControl != processControl) {
			throw new IllegalStateException("Venue process control is already installed");
		}
		this.processControl = java.util.Objects.requireNonNull(processControl);
	}

	/** Requests a successor handoff from a standalone MainVenue process. */
	public VenueProcess.RestartPlan requestProcessRestart(String successor,
			String sha256, long startupTimeoutMillis, covia.grid.Job job) {
		VenueProcess control = processControl;
		if (control == null) {
			throw new UnsupportedException(
				"Process restart is unavailable: this venue is not managed by MainVenue");
		}
		return control.requestRestart(successor, sha256, startupTimeoutMillis, job);
	}

	/** Whether a standalone MainVenue process manages this venue, so restart requests can be honoured. */
	public boolean hasProcessControl() {
		return processControl != null;
	}

	/** Installs the host's store maintenance seam (covia#452); the host owns the store, the Engine only relays. */
	public void setStoreControl(StoreControl storeControl) {
		if (this.storeControl != null && this.storeControl != storeControl) {
			throw new IllegalStateException("Venue store control is already installed");
		}
		this.storeControl = java.util.Objects.requireNonNull(storeControl);
	}

	/**
	 * The host's store maintenance seam, for venue-owned operations.
	 *
	 * @throws UnsupportedException when the host installed none
	 */
	public StoreControl storeControl() {
		StoreControl control = storeControl;
		if (control == null) {
			throw new UnsupportedException(
				"Store maintenance is unavailable: this venue's host installed no store control");
		}
		return control;
	}

	/**
	 * Legacy catalogue helper for manually started engines and tests. Installs
	 * defaults, publishes their assets and seeds MCP; does not perform recovery
	 * or secret provisioning. Use {@link #launch(Function)} for production startup.
	 * @param venue engine already prepared or started
	 */
	public static void addDemoAssets(Engine venue) {
		// As at launch, the adapters' assets and the catalog are one transaction
		venue.openBatch();
		try {
			registerDefaultAdapters(venue);
		} catch (RuntimeException | Error failure) {
			venue.discardBatch();
			throw failure;
		}
		venue.materialiseBootstrapState();
		venue.seedMcpServers();
	}

	/**
	 * Installs built-ins and configured modules and stores their assets
	 * without publishing the catalog: before the catalog is published, in one
	 * transaction.
	 */
	public static void installDefaultAdapters(Engine venue) {
		venue.openBatch();
		try {
			registerDefaultAdapters(venue);
		} catch (RuntimeException | Error failure) {
			venue.discardBatch();
			throw failure;
		}
		venue.writeRegistrations();
	}

	/** Registers the built-ins and configured modules. */
	private static void registerDefaultAdapters(Engine venue) {
		// Load operator-declared venue modules (external adapter jars) BEFORE
		// materialisation, so module ops enter the catalog with everyone
		// else's. Fail-fast on any load error — explicit config is explicit
		// intent.
		java.util.List<Modules.Discovered> modules = Modules.discoverModules(venue.config());
		try {
			registerBuiltIns(venue, builtInAdapters(modules));
		} catch (RuntimeException | Error failure) {
			Modules.close(modules, failure);
			throw failure;
		}
		Modules.registerModules(venue, modules);
	}

	/**
	 * The built-in adapters less any a discovered module replaces by name. That
	 * built-in never registers, so it cannot refuse the module's newer state.
	 */
	private static java.util.List<AAdapter> builtInAdapters(java.util.List<Modules.Discovered> modules) {
		java.util.Set<String> replaced = Modules.adapterNames(modules);
		java.util.List<AAdapter> builtIns = builtInAdapters();
		builtIns.removeIf(adapter -> replaced.contains(adapter.getName()));
		return builtIns;
	}

	/** New instances of the built-in adapters, in registration order; auth registers in prepare. */
	static java.util.List<AAdapter> builtInAdapters() {
		return new java.util.ArrayList<>(java.util.List.of(
			new TestAdapter(),
			new HTTPAdapter(),
			new OAuthAdapter(),
			new JVMAdapter(),
			new ConnectionsAdapter(),
			new FileAdapter(),
			new covia.adapter.ArchiveAdapter(),
			new SchemaAdapter(),
			new JSONAdapter(),
			new Orchestrator(),
			new TokenAdapter(),
			new CallableAdapter(),
			new RuleAdapter(),
			new MCPAdapter(),
			new LangChainAdapter(),
			new CoviaAdapter(),
			new covia.adapter.UserMemoryAdapter(),
			new covia.adapter.PreferencesAdapter(),
			new covia.adapter.SkillsAdapter(),
			new AssetAdapter(),
			new GridAdapter(),
			new covia.adapter.JobAdapter(),
			new covia.adapter.A2AAdapter(),
			new covia.adapter.RemoteAgentAdapter(),
			new covia.adapter.P2PAdapter(),
			new covia.adapter.tailscale.TailscaleAdapter(),
			new ConvexAdapter(),
			new covia.adapter.CryptoAdapter(),
			new AgentAdapter(),
			new SecretAdapter(),
			new covia.adapter.SchedulerAdapter(),
			new covia.adapter.websocket.WebSocketAdapter(),
			new UserAdapter(),
			new UCANAdapter(),
			new DLFSAdapter(),
			new VaultAdapter(),
			new LLMAgentAdapter(),
			new covia.adapter.agent.GoalTreeAdapter(),
			new covia.adapter.HITLAdapter(),
			new covia.adapter.notify.NotificationAdapter(),
			new covia.adapter.ProjectAdapter(),
			new covia.adapter.VenueAdapter()));
	}

	private static void registerBuiltIns(Engine venue, java.util.List<AAdapter> builtIns) {
		for (AAdapter adapter : builtIns) venue.registerAdapter(adapter);
		if (venue.getRegisteredAdapter("auth") == null) venue.registerAdapter(new AuthAdapter());
	}

	/**
	 * Materialises the adapter catalog and {@code /v/info/} snapshot together,
	 * with the assets of the adapters registered since the venue began to
	 * start. The complete snapshot is built and validated in a transaction's
	 * draft, then committed to the Engine's connected state with one atomic
	 * update, and creates no Jobs.
	 *
	 * <p>Before the venue has started, each adapter's writes are a
	 * subtransaction: an enabled adapter whose writes fail leaves none of
	 * them and is failed ({@link #adapterFailure}), still installed, and the
	 * rest commit; a disabled one's failure is logged. On a started venue any
	 * failure leaves the live state unchanged and is thrown.</p>
	 */
	public synchronized void materialiseBootstrapState() {
		writeBatch(true);
	}

	/**
	 * Begins a batch: registrations until {@link #writeBatch} wait to be
	 * written with it. Only before the catalog is published; a batch already
	 * open continues.
	 */
	private synchronized void openBatch() {
		if (unwritten == null && !catalogPublished) unwritten = new java.util.ArrayList<>();
	}

	/** Abandons a batch whose registrations failed: what they registered is not written. */
	private synchronized void discardBatch() {
		unwritten = null;
	}

	/** Writes a batch's registrations without publishing the catalog. */
	private synchronized void writeRegistrations() {
		writeBatch(false);
	}

	/**
	 * Writes the open batch's registrations in one transaction (see
	 * {@link #materialiseBootstrapState()}): the assets of each adapter it
	 * registered that is still registered and installed and, with
	 * {@code bootstrap}, the complete catalog and venue information. Then, on
	 * a started venue, starts the batch's live adapters, whose starts waited
	 * for their writes. Caller holds the engine monitor.
	 */
	private void writeBatch(boolean bootstrap) {
		java.util.List<AAdapter> batch = (unwritten == null) ? java.util.List.of() : unwritten;
		unwritten = null;
		java.util.List<AAdapter> storing = new java.util.ArrayList<>();
		for (AAdapter adapter : batch) {
			if (getRegisteredAdapter(adapter.getName()) == adapter && installedAdapters.contains(adapter)) {
				storing.add(adapter);
			}
		}
		java.util.List<AAdapter> publishing = new java.util.ArrayList<>();
		if (bootstrap) {
			for (String name : adapterRegistrationOrder) {
				AAdapter adapter = adapters.get(name);
				if (adapter != null) publishing.add(adapter);
			}
		}
		if (!storing.isEmpty() || bootstrap) {
			// Before the venue starts an adapter whose writes fail is failed, and the venue starts without it
			boolean starting = !isStarted();
			var failures = VenueBootstrapMaterializer.writeRegistrations(this, storing, publishing, bootstrap, starting);
			for (var failed : failures.entrySet()) {
				AAdapter adapter = failed.getKey();
				RuntimeException reported = adapterFailed(PUBLISHING_ADAPTER, adapter, failed.getValue());
				// A disabled adapter's failure is only logged, as when it cannot install
				if (adapters.get(adapter.getName()) == adapter) failAdapter(adapter, reported, false);
			}
		}
		// Set after any failed adapter is retracted: its catalog was never written
		if (bootstrap) catalogPublished = true;
		if (isStarted()) {
			for (AAdapter adapter : storing) {
				if (adapters.get(adapter.getName()) == adapter) startAdapter(adapter);
			}
		}
	}

	/** What failed when an adapter's assets, catalog or information cannot be written; the adapter's name follows. */
	public static final String PUBLISHING_ADAPTER = "Publishing adapter %s";

	/**
	 * Materialises the adapter catalog on its own.
	 *
	 * @deprecated The venue publishes the catalog itself, with the venue
	 *             information, before an embedder's startup hook runs (#564);
	 *             kept for embedders that still call it, for whom the call is
	 *             harmless and unnecessary.
	 */
	@Deprecated
	public synchronized void materialiseVOps() {
		if (unwritten != null) writeBatch(false);
		VenueBootstrapMaterializer.materialiseAdapterCatalog(this);
		catalogPublished = true;
	}

	/**
	 * Materialises the {@code /v/info/} snapshot on its own.
	 *
	 * @deprecated As {@link #materialiseVOps()}: the venue does this itself.
	 */
	@Deprecated
	public void materialiseVenueInfo() {
		VenueBootstrapMaterializer.materialiseVenueInformation(this);
	}

	/**
	 * Bridges MCP servers declared in the {@code mcp.servers} config block
	 * (#80): each is registered at VENUE scope, its tools materialised at
	 * {@code v/ops/mcp/<name>/<tool>}. Best-effort per server — a server that
	 * is down at boot logs a warning (run {@code v/ops/mcp/refresh} once it
	 * is reachable) and never blocks startup; the last-known bridged catalog
	 * from a previous boot persists on the lattice regardless.
	 */
	public void seedMcpServers() {
		AMap<AString, ACell> mcpConfig = config().getMCPConfig();
		ACell serversCell = (mcpConfig != null) ? mcpConfig.get(Strings.intern("servers")) : null;
		if (!(serversCell instanceof AMap)) return;
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> servers = (AMap<AString, ACell>) serversCell;
		for (var entry : servers.entrySet()) {
			AString name = entry.getKey();
			ACell spec = entry.getValue();
			try {
				AMap<AString, ACell> input = Maps.of(
					Fields.NAME, name,
					Strings.intern("url"), RT.getIn(spec, "url"),
					Strings.intern("scope"), Strings.intern("venue"));
				ACell auth = RT.getIn(spec, "auth");
				if (auth != null) input = input.assoc(Strings.intern("auth"), auth);
				jobManager.invokeInternal(Strings.create("v/ops/mcp/add-server"),
					input, venueContext()).join();
				log.info("Bridged config-declared MCP server '{}'", name);
			} catch (Exception e) {
				log.warn("Could not bridge config-declared MCP server '{}' at boot: {} — "
					+ "the last-known catalog (if any) remains; run v/ops/mcp/refresh "
					+ "when the server is reachable", name, e.getMessage());
			}
		}
	}

	/**
	 * Best-effort jar version lookup. Returns {@code "dev"} when running from
	 * IDE classes rather than a packaged jar.
	 */
	/**
	 * The venue's own version. The Maven descriptor the module jar carries
	 * ({@code META-INF/maven/ai.covia/venue/pom.properties}) comes first:
	 * shading and assembly into a host's fat jar preserve it, whereas the
	 * single manifest of such a jar names the host, so its
	 * {@code Implementation-Version} misreported an embedded venue (#420).
	 * The manifest is the fallback, then {@code "dev"}.
	 */
	public static String jarVersion() {
		return versionFrom(mavenDescriptor(), Engine.class.getPackage());
	}

	/** The version a Maven descriptor and a package resolve to — the descriptor first. */
	static String versionFrom(java.util.Properties descriptor, Package pkg) {
		String v = (descriptor != null) ? descriptor.getProperty("version") : null;
		if (v != null && !v.isBlank()) return v.trim();
		v = (pkg != null) ? pkg.getImplementationVersion() : null;
		return (v != null && !v.isBlank()) ? v : "dev";
	}

	private static java.util.Properties mavenDescriptor() {
		try (InputStream in = Engine.class.getResourceAsStream("/META-INF/maven/ai.covia/venue/pom.properties")) {
			if (in == null) return null;
			java.util.Properties p = new java.util.Properties();
			p.load(in);
			return p;
		} catch (IOException e) {
			return null;
		}
	}

	// ========== Adapter lifecycle ==========
	//
	// An adapter is REGISTERED once (configure → install → active or parked),
	// may be DISABLED / ENABLED any number of times (deregistered from
	// dispatch, catalog and v/info, instance retained), RECONFIGURED while
	// live, and REMOVED for good (module unload). The kernel marker is
	// informational; venue-authorised lifecycle operations remain decisive.
	// Every mutation that touches published introspection or catalog metadata
	// is one lattice transaction via the materialiser.

	/**
	 * Register an adapter: offers it its effective configuration
	 * ({@link #adapterConfig}) and installs it, enabled or not, then makes an
	 * enabled one active. An adapter is installed once it accepts its
	 * configuration, so it owns its jobs whether or not it is started
	 * (docs/ADAPTERS.md, Lifecycle). A non-kernel adapter whose config says
	 * {@code enabled: false} is parked as disabled, installed but not started.
	 * The registration is written before this returns, in one transaction: the
	 * adapter's installed assets, enabled or not, and once the catalog is
	 * published an active adapter's catalog declarations and information.
	 * While the venue starts, registrations are instead written together with
	 * the catalog's first publication ({@link #materialiseBootstrapState()}).
	 *
	 * <p>First, enabled or not, the adapter's state is migrated to its
	 * {@link AAdapter#stateVersion()}, unless the venue's start-up transaction
	 * already migrated it. Requires a prepared engine.</p>
	 *
	 * <p>Before the venue has started, an enabled adapter that refuses its
	 * configuration, or fails to install, has failed to start: it is
	 * registered enabled but failed ({@link #adapterFailure}), uninstalled,
	 * and the launch goes on without it. On a started venue the failure is
	 * thrown and nothing is registered. A disabled adapter that refuses or
	 * fails is parked uninstalled, and its failure only logged.</p>
	 *
	 * @param adapter The adapter instance to register
	 * @throws UnsupportedVersionException if the adapter's state is recorded at
	 *         a newer version than it supports; nothing is registered or written
	 * @throws ConfigurationException on a started venue, if an enabled adapter
	 *         refuses a setting in its venue configuration
	 * @throws FaultException on a started venue, if an enabled adapter fails
	 *         unexpectedly while being configured or installed
	 */
	public synchronized void registerAdapter(AAdapter adapter) {
		if (venueState == null) throw new IllegalStateException(ADAPTER_BEFORE_PREPARE);
		String clash = startingRuleClash(adapter);
		if (clash != null) throw new ConfigurationException(clash);
		// Adapters collected at start-up were migrated in the venue's start-up transaction.
		if (!migratedAtStart.remove(adapter)) migrateAdapterState(adapter);
		String name = adapter.getName();
		AAdapter previous = adapters.get(name);
		if (previous == null) previous = disabledAdapters.get(name);
		AMap<AString, ACell> cfg = adapterConfig(name);
		boolean disabled = CVMBool.FALSE.equals(cfg.get(Config.ENABLED));
		RuntimeException refused = null;
		try {
			offerConfiguration(adapter, cfg);
		} catch (RuntimeException failure) {
			// On a started venue whoever registered undoes it, as module
			// loading does. Before then a refused setting is a failure to
			// start: the venue launches without the adapter.
			if (isStarted() && !disabled) throw failure;
			refused = failure;
			logFailed(CONFIGURING_ADAPTER.formatted(name), failure);
		}
		RuntimeException notInstalled = (refused == null) ? installAdapter(adapter) : null;
		if (notInstalled != null && isStarted() && !disabled) throw notInstalled;
		if (disabled || refused != null || notInstalled != null) {
			park(adapter, previous);
			declareRules(name, adapter);
			if (refused != null) unconfiguredAdapters.add(name);
			RuntimeException failure = (refused != null) ? refused : notInstalled;
			if (failure != null && !disabled) adapterFailures.put(name, failure);
			if (failure == null) {
				log.info("Adapter '{}' disabled by configuration", name);
				storeParkedAssets(adapter);
			}
			return;
		}
		activate(adapter, previous, true);
		declareRules(name, adapter);
		unconfiguredAdapters.remove(name);
	}

	/**
	 * Stores the assets of a disabled adapter that installed: with the batch
	 * while the venue starts, else in a transaction of its own. A failure is
	 * the adapter's, and only logged, as a disabled adapter's failure to
	 * install is. Caller holds the engine monitor.
	 */
	private void storeParkedAssets(AAdapter adapter) {
		if (unwritten != null) {
			unwritten.add(adapter);
			return;
		}
		try {
			VenueBootstrapMaterializer.writeAdapter(this, adapter, null, false);
		} catch (RuntimeException | Error failure) {
			adapterFailed(PUBLISHING_ADAPTER, adapter, failure);
		}
	}

	/**
	 * Installs an adapter once ({@link AAdapter#install}): binds it to this
	 * engine and its state and declares its assets and catalog in memory,
	 * writing and starting nothing. A
	 * failure is reported as the adapter's ({@link #adapterFailed}) and leaves
	 * it uninstalled. Caller holds the engine monitor.
	 *
	 * @return null if the adapter is installed, else its failure as reported
	 */
	private RuntimeException installAdapter(AAdapter adapter) {
		if (installedAdapters.contains(adapter)) return null;
		try {
			adapter.install(this);
		} catch (RuntimeException | Error failure) {
			return adapterFailed(INSTALLING_ADAPTER, adapter, failure);
		}
		installedAdapters.add(adapter);
		return null;
	}

	/** What failed when an adapter's {@code install} fails; the adapter's name follows. */
	public static final String INSTALLING_ADAPTER = "Installing adapter %s";

	/**
	 * Adapters whose {@link AAdapter#install} has completed, by identity: each
	 * owns its jobs whether or not it is started. Guarded by the engine monitor.
	 */
	private final java.util.Set<AAdapter> installedAdapters =
		java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

	/**
	 * The installed adapter registered under a name, started or not: the one
	 * that owns the jobs dispatched to that name. Null if no adapter by that
	 * name is registered, or it never installed.
	 */
	synchronized AAdapter getInstalledAdapter(String name) {
		AAdapter adapter = getRegisteredAdapter(name);
		return (adapter != null && installedAdapters.contains(adapter)) ? adapter : null;
	}

	/** Parks a registering adapter with the disabled ones in place of {@code previous}. Caller holds the engine monitor. */
	private void park(AAdapter adapter, AAdapter previous) {
		String name = adapter.getName();
		retractAdapter(name);
		adapterFailures.remove(name);
		unconfiguredAdapters.remove(name);
		disabledAdapters.put(name, adapter);
		if (previous != null) adapterRegistryVersion.incrementAndGet();
		closeReplacedAdapter(previous);
	}

	public static final String ADAPTER_BEFORE_PREPARE = "Adapters are registered once the engine is prepared";

	/**
	 * Offers an adapter a configuration, from the venue config or a runtime
	 * reconfiguration. A setting the adapter refuses is its
	 * {@link ConfigurationException}, which reaches whoever supplied the
	 * settings as it is, like any Covia exception with a reason; any other
	 * exception escaping {@link AAdapter#configure} is the adapter's fault
	 * (docs/ERRORS.md). Returning means the adapter accepted the configuration.
	 */
	private void offerConfiguration(AAdapter adapter, AMap<AString, ACell> cfg) {
		try {
			adapter.configure(cfg, config.isStrictConfig());
		} catch (RuntimeException | Error failure) {
			throw FaultException.within(CONFIGURING_ADAPTER.formatted(adapter.getName()), adapter.faultOwner(), failure);
		}
	}

	/** What failed when an adapter's {@code configure} fails unexpectedly; the adapter's name follows. */
	public static final String CONFIGURING_ADAPTER = "Configuring adapter %s";

	/** Start-up adapters whose state the venue's start-up transaction migrated, until they register. */
	private final java.util.Set<AAdapter> migratedAtStart =
		java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

	/** An adapter's state migration rules, as plain data for {@link VenueState}. */
	static VenueState.AdapterMigration migrationOf(AAdapter adapter) {
		return adapter.stateMigration();
	}

	/**
	 * Migrates the venue and every installed adapter's state, enabled or
	 * disabled, in one venue transaction. Callable at any time on a prepared or
	 * started engine: migration is not only a start-up event. Writes made while
	 * it runs are kept, and current state is not rewritten. An adapter installed
	 * afterwards migrates as it registers.
	 *
	 * @throws UnsupportedVersionException if the venue, or an installed
	 *         adapter's stored state, is at a newer version than supported;
	 *         nothing is written
	 */
	public synchronized void migrate() {
		if (venueState == null) throw new IllegalStateException(MIGRATE_BEFORE_PREPARE);
		java.util.List<AAdapter> installed = new java.util.ArrayList<>();
		for (String name : adapterRegistrationOrder) {
			AAdapter adapter = adapters.get(name);
			if (adapter != null) installed.add(adapter);
		}
		installed.addAll(disabledAdapters.values());
		venueState.migrate(SecretStore.keys(getKeyPair()), migrationsOf(installed));
	}

	public static final String MIGRATE_BEFORE_PREPARE = "A venue is migrated once the engine is prepared";

	/**
	 * The migration rules of adapters starting with the venue, in registration
	 * order. A later adapter of the same name replaces an earlier one, so only
	 * its rules apply.
	 */
	private static java.util.List<VenueState.AdapterMigration> migrationsOf(java.util.List<AAdapter> adapters) {
		java.util.LinkedHashMap<String, VenueState.AdapterMigration> byName = new java.util.LinkedHashMap<>();
		for (AAdapter adapter : adapters) {
			byName.remove(adapter.getName());
			byName.put(adapter.getName(), migrationOf(adapter));
		}
		return java.util.List.copyOf(byName.values());
	}

	/**
	 * Brings a later-registered adapter's state to the version it supports, in
	 * its own venue transaction. Current state is not rewritten.
	 */
	private void migrateAdapterState(AAdapter adapter) {
		VenueState.AdapterMigration migration = migrationOf(adapter);
		long before = venueState.adapterVersion(migration.name());
		venueState.migrateAdapter(migration);
		if (before != migration.supported()) {
			log.info("Adapter '{}' state migrated from version {} to {}", migration.name(), before, migration.supported());
		}
	}

	/** Withdraw live publication and dispatch under the engine monitor. */
	private AAdapter retractAdapter(String name) {
		AAdapter adapter = adapters.get(name);
		if (adapter == null) return null;
		if (catalogPublished) VenueBootstrapMaterializer.dematerialiseAdapter(this, adapter);
		adapters.remove(name);
		adapterRegistrationOrder.remove(name);
		return adapter;
	}

	/**
	 * Install (once) and publish an adapter, replacing {@code previous}.
	 * With {@code start}, a started engine also starts it, and a failed start
	 * rolls the registration back and throws; without, the caller starts it.
	 * A live adapter has no failure. Caller holds the engine monitor.
	 */
	private void activate(AAdapter adapter, AAdapter previous, boolean start) {
		String name = adapter.getName();
		boolean previousActive = previous != null && adapters.get(name) == previous;
		// An instance being enabled or restarted goes back among the parked ones,
		// not closed, if this fails; a parked one restored keeps its failure.
		boolean parked = disabledAdapters.get(name) == adapter;
		RuntimeException parkedFailure = adapterFailures.get(name);
		java.util.List<String> previousOrder = java.util.List.copyOf(adapterRegistrationOrder);
		RuntimeException notInstalled = installAdapter(adapter);
		if (notInstalled != null) throw notInstalled;
		new covia.venue.auth.AuthMethods(this).validateAdapter(adapter);
		covia.venue.auth.VenueProofs.validateAdapter(adapter);
		// While the venue starts, written and started with the catalog's publication
		boolean batched = unwritten != null;
		if (batched) {
			unwritten.add(adapter);
		} else {
			VenueBootstrapMaterializer.writeAdapter(this, adapter, previous, catalogPublished);
		}
		adapters.put(name, adapter);
		disabledAdapters.remove(name);
		adapterFailures.remove(name);
		adapterRegistrationOrder.remove(name);
		adapterRegistrationOrder.add(name);
		adapterRegistryVersion.incrementAndGet();
		// The instance this one replaces stops before this one starts, so their
		// workers never run together; a failed start restarts it below.
		boolean replacing = previousActive && previous != adapter && isStarted();
		try {
			if (replacing) previous.stop();
			resumeAdapterUserDeletions(adapter);
			if (start && isStarted() && !batched) adapter.start();
		} catch (RuntimeException | Error failure) {
			// A failed worker start must not leave a dispatchable partial adapter,
			// including when module loading has not yet recorded its registration.
			adapters.remove(name, adapter);
			adapterRegistrationOrder.clear();
			adapterRegistrationOrder.addAll(previousOrder);
			if (previousActive && previous != adapter) adapters.put(name, previous);
			else adapterRegistrationOrder.remove(name);
			if (!previousActive && previous != null && previous != adapter) {
				disabledAdapters.put(name, previous);
			}
			if (parked) disabledAdapters.put(name, adapter);
			if (parkedFailure != null && disabledAdapters.containsKey(name)) adapterFailures.put(name, parkedFailure);
			try {
				if (catalogPublished) {
					if (previousActive && previous != adapter) {
						VenueBootstrapMaterializer.replaceAdapter(this, adapter, previous);
					} else {
						VenueBootstrapMaterializer.dematerialiseAdapter(this, adapter);
					}
				}
			} catch (RuntimeException | Error rollbackFailure) {
				failure.addSuppressed(rollbackFailure);
			}
			if (!parked) installedAdapters.remove(adapter);
			if (!parked && adapter instanceof AutoCloseable closeable) {
				try { closeable.close(); }
				catch (Exception closeFailure) { failure.addSuppressed(closeFailure); }
			}
			// Live again, and only now the failed replacement is closed. If it
			// cannot start again, it is left failed.
			if (replacing) {
				RuntimeException restartFailure = startAdapter(previous);
				if (restartFailure != null) failure.addSuppressed(restartFailure);
			}
			adapterRegistryVersion.incrementAndGet();
			throw failure;
		}
		if (previous != adapter) closeReplacedAdapter(previous);
		log.info("Registered adapter: {} ({} primitives)", name,
			adapter.pendingCatalogEntries.size());
	}

	private void closeReplacedAdapter(AAdapter previous) {
		if (previous == null) return;
		installedAdapters.remove(previous);
		if (!(previous instanceof AutoCloseable closeable)) return;
		try {
			closeable.close();
		} catch (Exception e) {
			log.warn("Failed to close replaced adapter {}", previous.getName(), e);
		}
	}

	/**
	 * Version of the active adapter set: changes whenever an adapter is
	 * activated, disabled or removed. Consumers holding a derived snapshot
	 * compare against this to know when to rebuild.
	 */
	public long adapterRegistryVersion() {
		return adapterRegistryVersion.get();
	}

	/** An adapter name this venue has not registered; the name follows. */
	public static final String UNKNOWN_ADAPTER = "Unknown adapter: ";
	/** Why an operation of a failed adapter is refused; the adapter's name follows. */
	public static final String ADAPTER_NOT_RUNNING = "Adapter %s is not running";
	/** Why a disabled adapter is not restarted; the adapter's name follows. */
	public static final String ADAPTER_IS_DISABLED = "Adapter %s is disabled; enable it instead";
	/** Why an adapter is not restarted before the venue has started. */
	public static final String RESTART_BEFORE_START = "Adapters are restarted once the venue has started";
	/** What failed when an adapter's {@code start} fails; the adapter's name follows. */
	public static final String STARTING_ADAPTER = "Starting adapter %s";
	/** What failed when an adapter's {@code stop} fails; the adapter's name follows. */
	public static final String STOPPING_ADAPTER = "Stopping adapter %s";

	private static NotFoundException unknownAdapter(String name) {
		return new NotFoundException(UNKNOWN_ADAPTER + name, name);
	}

	/**
	 * Enabled adapters that are not running, by name, each with the failure
	 * that left it so: it could not start, or could not take back its settings
	 * after refusing a change (docs/ADAPTERS.md, Lifecycle). Each is parked
	 * with the disabled adapters, so it is treated as a stopped one: nothing
	 * reaches it through {@link #getAdapter} and its live introspection is
	 * retracted. Cleared when it starts, is disabled, replaced or removed.
	 */
	private final ConcurrentHashMap<String, RuntimeException> adapterFailures = new ConcurrentHashMap<>();

	/**
	 * Why an enabled adapter is not running, or null when it is running, is
	 * disabled or is unknown. A failed adapter is treated as a stopped one:
	 * its operations are refused ({@link #ADAPTER_NOT_RUNNING}), and
	 * {@link #getAdapter} does not return it, so nothing else in the venue
	 * uses it either. {@link #restartAdapter} tries it again.
	 *
	 * @param name Adapter name
	 * @return the reason, or null
	 */
	public String adapterFailure(String name) {
		RuntimeException failure = adapterFailures.get(name);
		return (failure == null) ? null : failure.getMessage();
	}

	/**
	 * Starts a live adapter's workers. Its failure is the adapter's alone: the
	 * failure is reported as the adapter's (docs/ERRORS.md) and the adapter
	 * is taken out of service ({@link #failAdapter}). Caller holds the engine
	 * monitor.
	 *
	 * @return null when the adapter started, else its failure as reported
	 */
	private RuntimeException startAdapter(AAdapter adapter) {
		try {
			adapter.start();
			return null;
		} catch (RuntimeException | Error failure) {
			RuntimeException reported = adapterFailed(STARTING_ADAPTER, adapter, failure);
			failAdapter(adapter, reported, true);
			return reported;
		}
	}

	/**
	 * Takes an enabled adapter out of service, as a disable would but leaving
	 * it enabled: a live one is withdrawn from dispatch and live
	 * introspection and parked; with {@code stop}, whatever it runs is
	 * stopped, a failure to stop kept on the reason; and the reason is
	 * recorded. Caller holds the engine monitor.
	 */
	private void failAdapter(AAdapter adapter, RuntimeException reason, boolean stop) {
		String name = adapter.getName();
		if (adapters.get(name) == adapter) {
			retractAdapter(name);
			disabledAdapters.put(name, adapter);
			adapterRegistryVersion.incrementAndGet();
		}
		if (stop) {
			try {
				adapter.stop();
			} catch (RuntimeException | Error stopFailure) {
				reason.addSuppressed(stopFailure);
			}
		}
		adapterFailures.put(name, reason);
	}

	/**
	 * Adapters, by name, whose settings may differ from their effective
	 * configuration: they refused it, and could not take back the settings
	 * they had. Enabling or restarting one offers it its effective
	 * configuration first. Cleared when it accepts a configuration, or is
	 * replaced or removed.
	 */
	private final java.util.Set<String> unconfiguredAdapters = ConcurrentHashMap.newKeySet();

	/**
	 * After an adapter refused a change by throwing, offers it the settings it
	 * had, so it carries on as before. If it cannot take them back either, it
	 * is unconfigured: an enabled adapter is taken out of service, failed with
	 * that failure as its reason, and enabling or restarting it offers it its
	 * effective configuration again. That failure is kept on the refusal.
	 * Caller holds the engine monitor.
	 */
	private void restoreConfiguration(AAdapter adapter, AMap<AString, ACell> previous, RuntimeException refused) {
		String name = adapter.getName();
		RuntimeException unrestored;
		try {
			offerConfiguration(adapter, previous);
			return;
		} catch (RuntimeException failure) {
			unrestored = failure;
		}
		refused.addSuppressed(unrestored);
		unconfiguredAdapters.add(name);
		log.warn(SETTINGS_NOT_RESTORED.formatted(name, unrestored.getMessage()));
		// Workers run only on a started engine.
		if (adapters.get(name) == adapter) failAdapter(adapter, unrestored, isStarted());
	}

	/** Logged when an adapter cannot take back its settings after refusing a change; its name and why follow. */
	public static final String SETTINGS_NOT_RESTORED = "Adapter %s refused a change and could not take back its settings: %s";

	/**
	 * A failure in an adapter's own lifecycle step, as the venue reports it: a
	 * Covia exception with a reason as it is, logged at WARN with that reason;
	 * anything else as the adapter's fault, logged once at ERROR, as an
	 * integrity failure is.
	 */
	private static RuntimeException adapterFailed(String what, AAdapter adapter, Throwable failure) {
		String step = what.formatted(adapter.getName());
		RuntimeException reported = FaultException.within(step, adapter.faultOwner(), failure);
		logFailed(step, reported);
		return reported;
	}

	/**
	 * Logs a failure already reported: the venue's own failure (a fault or an
	 * integrity failure) was logged at ERROR where it was reported, anything
	 * else at WARN.
	 */
	private static void logFailed(String step, RuntimeException reported) {
		if (!CoviaException.isVenueFailure(reported)) log.warn("{} failed: {}", step, reported.getMessage());
	}

	/**
	 * Restarts an enabled adapter, running or failed: stops its workers, offers
	 * it its effective configuration ({@link #adapterConfig}) again, publishes
	 * a failed one again and starts it, so it never starts on settings it has
	 * not accepted. If any step fails, the adapter is left failed, with that
	 * failure as its reason, and the failure is thrown.
	 *
	 * @param name Adapter name
	 * @throws NotFoundException if the adapter is unknown
	 * @throws InvalidStateException if the adapter is disabled
	 * @throws StillStartingException before the venue has started
	 * @throws covia.exception.CoviaException the failure of the step that failed: a Covia
	 *         exception with a reason as the adapter raised it, or a
	 *         {@link FaultException} for anything else
	 */
	public synchronized void restartAdapter(String name) {
		AAdapter adapter = adapters.get(name);
		boolean live = adapter != null;
		if (!live) {
			adapter = disabledAdapters.get(name);
			if (adapter == null) throw unknownAdapter(name);
			if (!adapterFailures.containsKey(name)) throw new InvalidStateException(ADAPTER_IS_DISABLED.formatted(name));
		}
		if (!isStarted()) throw new StillStartingException(RESTART_BEFORE_START);
		// Stopping is idempotent, so a failed adapter is stopped again: a stop
		// that failed before is tried again. One never installed never ran.
		if (installedAdapters.contains(adapter)) {
			try {
				adapter.stop();
			} catch (RuntimeException | Error failure) {
				RuntimeException reported = adapterFailed(STOPPING_ADAPTER, adapter, failure);
				failAdapter(adapter, reported, false);
				throw reported;
			}
		}
		RuntimeException refused = null;
		try {
			offerConfiguration(adapter, adapterConfig(name));
		} catch (RuntimeException failure) {
			refused = failure;
		}
		if (refused != null) {
			unconfiguredAdapters.add(name);
			failAdapter(adapter, refused, false);
			throw refused;
		}
		unconfiguredAdapters.remove(name);
		// A failed adapter keeps its failure if publishing it fails.
		if (!live) activate(adapter, null, false);
		RuntimeException failed = startAdapter(adapter);
		if (failed != null) throw failed;
		log.info("Restarted adapter: {}", name);
	}

	/**
	 * Disable an active adapter: retract its {@code v/info/adapters/<name>}
	 * record, stop dispatching to it, then {@linkplain AAdapter#stop() stop} its
	 * workers. Durable catalog metadata remains. The instance
	 * is retained (not closed) so {@link #enableAdapter} restores it exactly.
	 * Its jobs stay its own: work in flight runs on, as the adapter's policy
	 * decides, and new work for them (messages, pause, resume) is refused.
	 *
	 * A failed adapter is disabled by forgetting its failure and stopping it
	 * again, which tries again a stop that failed.
	 *
	 * @param name Adapter name
	 * @return true if the adapter was enabled, running or failed, and is now
	 *         disabled; false if it was already disabled
	 * @throws NotFoundException if the adapter is unknown
	 */
	public synchronized boolean disableAdapter(String name) {
		AAdapter adapter = adapters.get(name);
		if (adapter == null) {
			AAdapter parked = disabledAdapters.get(name);
			if (parked == null) throw unknownAdapter(name);
			if (adapterFailures.remove(name) == null) return false;
			log.info("Disabled adapter: {}", name);
			// Stopping is idempotent: a stop that failed before is tried again.
			if (isStarted() && installedAdapters.contains(parked)) parked.stop();
			return true;
		}
		retractAdapter(name);
		disabledAdapters.put(name, adapter);
		adapterRegistryVersion.incrementAndGet();
		log.info("Disabled adapter: {}", name);
		if (isStarted()) adapter.stop();
		return true;
	}

	/**
	 * Enable a disabled or failed adapter: install it if it never was,
	 * overwrite its catalog paths, publish {@code v/info/adapters/<name>},
	 * resume dispatch and, once the venue has started, start it. One that was
	 * never installed, or could not take back its settings after refusing a
	 * change, is offered its effective configuration first. If it refuses a
	 * setting or fails to start, it is left enabled but failed (see
	 * {@link #adapterFailure}) and the failure is thrown;
	 * {@link #restartAdapter} tries it again.
	 *
	 * @param name Adapter name
	 * @return true if the adapter was disabled or failed and is now active;
	 *         false if it was already active
	 * @throws NotFoundException if the adapter is unknown
	 * @throws ConfigurationException if the adapter refuses a setting in the
	 *         venue's configuration for it
	 * @throws covia.exception.CoviaException the failure of its start: a Covia exception with
	 *         a reason as the adapter raised it, or a {@link FaultException}
	 *         for anything else, including an unexpected failure while it is
	 *         configured
	 */
	public synchronized boolean enableAdapter(String name) {
		AAdapter adapter = disabledAdapters.get(name);
		if (adapter == null) {
			if (adapters.containsKey(name)) return false;
			throw unknownAdapter(name);
		}
		if (!installedAdapters.contains(adapter) || unconfiguredAdapters.contains(name)) {
			try {
				offerConfiguration(adapter, adapterConfig(name));
			} catch (RuntimeException refused) {
				// A refused setting is a failure to start: enabled, but failed.
				unconfiguredAdapters.add(name);
				adapterFailures.put(name, refused);
				logFailed(CONFIGURING_ADAPTER.formatted(name), refused);
				throw refused;
			}
		}
		unconfiguredAdapters.remove(name);
		activate(adapter, null, false);
		if (isStarted()) {
			RuntimeException failed = startAdapter(adapter);
			if (failed != null) throw failed;
		}
		return true;
	}

	/**
	 * Apply a new effective configuration to a registered adapter (active or
	 * disabled) and record it as the runtime override returned by
	 * {@link #adapterConfig}. The adapter sees the change through
	 * {@link AAdapter#configure} and decides what it means for its work. If it
	 * throws, the change is refused and the
	 * adapter is offered its previous configuration again; should it refuse
	 * that too, it is stopped and left failed (see {@link #adapterFailure}),
	 * and enabling or restarting it offers it its configuration again.
	 *
	 * @param name Adapter name
	 * @param cfg The complete new effective configuration
	 * @throws NotFoundException if the adapter is unknown
	 * @throws ConfigurationException if the adapter refuses a setting in the
	 *         configuration
	 * @throws covia.exception.CoviaException whatever else the adapter raised
	 *         as it refused the change: a Covia exception with a reason as it
	 *         is, such as an {@link UnavailableException} for work it could not
	 *         restart, or a {@link FaultException} for anything unexpected
	 */
	public synchronized void configureAdapter(String name, AMap<AString, ACell> cfg) {
		AAdapter adapter = adapters.get(name);
		if (adapter == null) adapter = disabledAdapters.get(name);
		if (adapter == null) throw unknownAdapter(name);
		if (cfg == null) cfg = Maps.empty();
		AMap<AString, ACell> previous = adapterConfig(name);
		try {
			offerConfiguration(adapter, cfg);
		} catch (RuntimeException refused) {
			restoreConfiguration(adapter, previous, refused);
			throw refused;
		}
		unconfiguredAdapters.remove(name);
		runtimeAdapterConfig.put(name, cfg);
		// Authentication finishing under the previous configuration must retry.
		adapterRegistryVersion.incrementAndGet();
		// The adapter's published facts (AAdapter.info) follow its effective config.
		if (catalogPublished && adapters.containsKey(name)) {
			VenueBootstrapMaterializer.materialiseAdapterInfo(this, adapter);
		}
		log.info("Reconfigured adapter: {}", name);
	}

	/**
	 * The effective configuration for an adapter: the runtime override set by
	 * {@link #configureAdapter} if any, else the static
	 * {@code adapters.<name>} block. Never null. Adapters should read their
	 * settings through this rather than {@code config().getAdapterConfig()}
	 * so runtime reconfiguration reaches them.
	 */
	public AMap<AString, ACell> adapterConfig(String name) {
		AMap<AString, ACell> override = runtimeAdapterConfig.get(name);
		return (override != null) ? override : config.getAdapterConfig(name);
	}

	/** True if the adapter is one the venue itself depends on (see {@link #KERNEL_ADAPTERS}). */
	public boolean isKernelAdapter(String name) {
		return KERNEL_ADAPTERS.contains(name);
	}

	/**
	 * Get an active adapter by name: one that is enabled and has not failed.
	 * @param name The name of the adapter to retrieve
	 * @return The adapter instance, or null if not found, disabled or failed
	 */
	public AAdapter getAdapter(String name) {
		return adapters.get(name);
	}

	/** Active or parked adapter, for module lifecycle bookkeeping. */
	synchronized AAdapter getRegisteredAdapter(String name) {
		AAdapter adapter = adapters.get(name);
		return (adapter != null) ? adapter : disabledAdapters.get(name);
	}

	/**
	 * Check if an active adapter with the given name exists
	 * @param name The name of the adapter to check
	 * @return true if the adapter exists, is enabled and has not failed
	 */
	public boolean hasAdapter(String name) {
		return adapters.containsKey(name);
	}

	/**
	 * Remove an adapter for good (active or disabled): retract its live
	 * introspection, close it if {@link AutoCloseable}, and forget it. Canonical
	 * catalog metadata remains until overwritten or explicitly deleted.
	 *
	 * @param name The name of the adapter to remove
	 * @return The removed adapter, or null if not found
	 */
	public synchronized AAdapter removeAdapter(String name) {
		AAdapter removed = adapters.get(name);
		if (removed != null) {
			retractAdapter(name);
			adapterRegistryVersion.incrementAndGet();
		} else {
			removed = disabledAdapters.remove(name);
		}
		if (removed == null) return null;
		declareRules(name, null);
		installedAdapters.remove(removed);
		runtimeAdapterConfig.remove(name);
		adapterFailures.remove(name);
		unconfiguredAdapters.remove(name);
		if (removed instanceof AutoCloseable closeable) {
			try {
				closeable.close();
			} catch (Exception e) {
				log.warn("Failed to close removed adapter {}", name, e);
			}
		}
		log.info("Removed adapter: {}", name);
		return removed;
	}

	/**
	 * The first registered adapter implementing an interface — the seam by
	 * which a core operation reaches a capability an optional module supplies
	 * (a {@link covia.adapter.TextExtractor} from covia-documents behind
	 * {@code file:read mode=extract}). Null when none is registered; the
	 * caller then fails naming the module rather than degrading silently.
	 */
	public <T> T findAdapter(Class<T> type) {
		for (String name : getAdapterNames()) {
			AAdapter adapter = getAdapter(name);
			if (type.isInstance(adapter)) return type.cast(adapter);
		}
		return null;
	}

	/**
	 * Get all active adapter names
	 * @return Set of all registered adapter names that are enabled and have not failed
	 */
	public java.util.Set<String> getAdapterNames() {
		return adapters.keySet();
	}

	/** Active adapters in operator precedence order, oldest to newest. */
	public synchronized java.util.List<String> getAdapterNamesInRegistrationOrder() {
		return java.util.List.copyOf(adapterRegistrationOrder);
	}

	/**
	 * Get the names of registered adapters that are not active: disabled, or
	 * enabled but failed ({@link #adapterFailure}).
	 * @return Set of disabled and failed adapter names
	 */
	public java.util.Set<String> getDisabledAdapterNames() {
		return disabledAdapters.keySet();
	}

	// ========== Modules ==========

	/** Records a loaded module; publishes its {@code v/info/modules} entry once the catalog exists. */
	synchronized void addModule(Modules.LoadedModule module) {
		modules.remove(module.name());
		modules.put(module.name(), module);
		if (catalogPublished) VenueBootstrapMaterializer.materialiseModule(this, module);
	}

	/** Forgets a module and retracts its {@code v/info/modules} entry. */
	synchronized void dropModule(Modules.LoadedModule module) {
		if (modules.get(module.name()) != module) return;
		modules.remove(module.name());
		if (catalogPublished) VenueBootstrapMaterializer.dematerialiseModule(this, module.name());
	}

	/** A loaded module by name, or null. */
	public synchronized Modules.LoadedModule getModule(String name) {
		return modules.get(name);
	}

	/** Loaded modules in load order (snapshot). */
	public synchronized java.util.List<Modules.LoadedModule> getModules() {
		return java.util.List.copyOf(modules.values());
	}

	/**
	 * The module that registered the adapter now registered under this name,
	 * or null for a built-in or one registered apart from any module.
	 */
	public synchronized Modules.LoadedModule moduleOf(String adapterName) {
		return moduleOf(getRegisteredAdapter(adapterName));
	}

	/**
	 * The module that registered {@code adapter} ({@link Modules.LoadedModule#owns}),
	 * or null for a built-in, an embedder's or a null adapter.
	 */
	public synchronized Modules.LoadedModule moduleOf(AAdapter adapter) {
		for (Modules.LoadedModule module : modules.values()) {
			if (module.owns(adapter)) return module;
		}
		return null;
	}

	/**
	 * Stores an asset in the venue-level CAS, at once. Adapters' installed
	 * assets are not stored this way: the venue writes them when it publishes
	 * their registration.
	 */
	public Hash storeAsset(AString meta, ACell content) {
		return storeAsset(meta, RT.ensureMap(JSON.parse(meta)), content);
	}

	/**
	 * Stores an asset in the venue-level CAS from its metadata text and that
	 * text's parse, for a caller that has already parsed it. The two must match:
	 * the text is stored as given, and the map's hash is the asset's id.
	 *
	 * @param meta JSON metadata text
	 * @param metaMap The parse of {@code meta}, or null if it is not a JSON object
	 * @param content Content, or null
	 * @return The asset's id
	 * @throws IllegalArgumentException if metaMap is null
	 */
	public Hash storeAsset(AString meta, AMap<AString, ACell> metaMap, ACell content) {
		Hash id = venueState.assets().store(meta, metaMap, content);
		log.debug("Stored asset {} : {}", id, metaMap.get(Fields.NAME));
		return id;
	}

	public static final String STORE_UNAUTHENTICATED = "Authentication required to store assets";

	/**
	 * Stores an asset in the caller's per-user CAS namespace.
	 */
	public Hash storeUserAsset(AString meta, ACell content, RequestContext ctx) {
		AString callerDID = ctx.getUserDID();
		if (callerDID == null) throw new AuthException(STORE_UNAUTHENTICATED);
		User user = getVenueState().users().ensure(callerDID);
		AMap<AString, ACell> metaMap = RT.ensureMap(JSON.parse(meta));
		Hash id = user.assets().store(meta, metaMap, content);
		log.info("Stored user asset {} : {} (user: {})", id, metaMap.get(Fields.NAME), callerDID);
		return id;
	}

	/**
	 * Gets venue-level assets (adapter registrations).
	 */
	public AMap<ABlob, AVector<?>> getAssets() {
		return venueState.assets().getAll();
	}

	/**
	 * Get the Auth instance for user management.
	 * @return Auth instance
	 */
	public Auth getAuth() {
		return auth;
	}

	/**
	 * A started venue with a fresh key pair, mounted in an in-memory
	 * application of its own, on a clock held at the current time and with no
	 * update timer: nothing fires unless its application is updated. For unit
	 * tests and throwaway use.
	 */
	public static Engine createTemp(AMap<AString,ACell> config) {
		return createTemp(DrivenClock.at(Instant.now()), config);
	}

	/**
	 * As {@link #createTemp(AMap)}, on the given clock. On a {@link DrivenClock}
	 * move it, then update the {@linkplain #application() application} to act
	 * on the new time.
	 */
	public static Engine createTemp(VenueClock clock, AMap<AString,ACell> config) {
		var host = LatticeHost.create(new MemoryStore());
		var application = host.addApplication(new CoviaApplication(host, clock));
		try {
			return application.mount(AKeyPair.generate(), config).start();
		} catch (IOException e) {
			throw new Error(e);
		}
	}

	/**
	 * As {@link #createTemp(AMap)}, on the system clock, so scheduled events
	 * fire by themselves. For integration and smoke tests.
	 */
	public static Engine createRealTime(AMap<AString,ACell> config) {
		return createTemp(VenueClock.SYSTEM, config);
	}

	/**
	 * Compatibility lookup for internal hash-based operation resolution.
	 *
	 * <p>Checks the caller first, then the venue catalog because installed
	 * operations have historically been invoked by hash. User-facing asset APIs,
	 * where a bare hash means {@code <callerDID>/a/<hash>}, use the exact-DID
	 * overload and never enter this compatibility fallback.</p>
	 */
	public AVector<?> getAssetRecord(Hash assetID, RequestContext ctx) {
		AString callerDID = (ctx != null) ? ctx.getUserDID() : null;
		AVector<?> callerRecord = getAssetRecord(assetID, callerDID);
		if (callerRecord != null) return callerRecord;
		// Compatibility for internal operation resolution: many installed
		// definitions are invoked by their hash. User-facing REST resolution does
		// not use this fallback; it calls the exact-DID overload above.
		return venueState.assets().get(assetID);
	}

	/**
	 * Get an asset record by Hash from one explicitly named DID namespace.
	 * The venue DID names the venue catalog; every other DID names exactly that
	 * user's {@code /a} store. There is deliberately no cross-namespace fallback.
	 */
	public AVector<?> getAssetRecord(Hash assetID, AString userDID) {
		if (assetID == null || userDID == null) return null;
		if (userDID.equals(getDIDString())) return venueState.assets().get(assetID);
		if (webDID != null && userDID.equals(webDID)) return venueState.assets().get(assetID);
		User user = getVenueState().users().user(userDID);
		return (user != null) ? user.assets().get(assetID) : null;
	}

	/**
	 * Compatibility Asset lookup: caller namespace first, then venue catalog.
	 */
	public Asset getAsset(Hash assetID, RequestContext ctx) {
		AVector<?> arec = getAssetRecord(assetID, ctx);
		if (arec == null) return null;
		AString metaString = RT.ensureString(arec.get(AssetStore.POS_JSON));
		if (metaString == null) return null;
		return Asset.create(assetID, metaString);
	}

	/**
	 * Get an Asset by its Hash ID from venue-level store (no user context).
	 */
	public Asset getAsset(Hash assetID) {
		AVector<?> arec=venueState.assets().get(assetID);
		if (arec==null) return null;
		AString metaString = RT.ensureString(arec.get(AssetStore.POS_JSON));
		if (metaString==null) return null;
		return Asset.create(assetID, metaString);
	}

	/**
	 * Get metadata as a JSON string
	 * @param assetID
	 * @return Metadata string for the given Asset ID, or null if not found
	 */
	public AString getMetadata(Hash assetID) {
		AVector<?> arec=venueState.assets().get(assetID);
		if (arec==null) return null;
		return RT.ensureString(arec.get(AssetStore.POS_JSON));
	}

	/**
	 * Get metadata as a structured value
	 * @param assetID Asset ID of operation
	 * @return Metadata value, or null if not valid metadata
	 */
	@SuppressWarnings("unchecked")
	public AMap<AString,ACell> getMetaValue(Hash assetID) {
		AVector<?> arec=venueState.assets().get(assetID);
		if (arec==null) return null;
		// instanceof — RT.castMap(null) returns an empty map, which would
		// violate the "null if not valid metadata" contract.
		ACell meta = arec.get(AssetStore.POS_META);
		return (meta instanceof AMap) ? (AMap<AString, ACell>) meta : null;
	}

	// ========== Path resolution ==========
	//
	// This module provides two layered resolution functions:
	//
	// 1. resolvePath(ref, ctx) — pure single-step path navigation. Returns
	//    the LITERAL value at the resolved local lattice cell as an ACell.
	//    Handles: bare hex hash, /a/<hash>, /o/<name>, /v/<path> (future),
	//    local DID URLs, plain workspace paths. Returns null for remote
	//    DIDs and unresolvable refs. NEVER chases references; NEVER
	//    interprets values; NEVER recurses.
	//
	// 2. resolveAsset(ref, ctx) — composes resolvePath + Asset.fromMeta,
	//    with a separate branch for remote DID URLs that creates federated
	//    Operation handles. The legacy bare-name registry fallback is also
	//    here as a deprecated final step.
	//
	// The split is per OPERATIONS.md §4: read-side ops use resolvePath
	// (which gives them universal resolution); op-invocation paths use
	// resolveAsset (which adds asset interpretation and federation).
	//
	// There is NO automatic reference-following anywhere. A user pin at
	// /o/<name> that contains a non-asset value (e.g. a string or a map
	// without an "operation" field) is opaque data, not a reference. This
	// keeps the resolver primitive simple and explicit.


	/**
	 * A physical path in a user's local namespace. Relative paths belong to the
	 * caller; DID URL paths name their owner explicitly.
	 */
	public record UserPathTarget(AString ownerDID, User user, convex.core.data.Path path, AString resource) {}

	private record ParsedUserPath(AString ownerDID, convex.core.data.Path path, AString resource) {}

	/**
	 * Resolves a physical user path without applying an access policy. This is
	 * the common location primitive for adapters that enforce their capability
	 * at the point of action.
	 *
	 * @param create whether to create an absent target user namespace
	 */
	public UserPathTarget resolveUserPath(RequestContext ctx, AString ref, boolean create) {
		ParsedUserPath parsed = parseUserPath(ctx, ref);
		return locateUserPath(parsed, create);
	}

	/**
	 * Authorises and resolves a physical user path. Authorisation precedes
	 * optional namespace creation, so a denied delegated write has no side
	 * effects.
	 */
	public UserPathTarget requireUserPath(RequestContext ctx, AString ref, AString ability, boolean create) {
		ParsedUserPath parsed = parseUserPath(ctx, ref);
		requireLocalAccess(ctx, parsed.resource(), ability);
		return locateUserPath(parsed, create);
	}

	public static final String USER_PATH_UNAUTHENTICATED = "User path resolution requires an authenticated user";
	/** The wording of {@link #noNamespaceMessage}: the namespaces a caller can use (GRID_LATTICE_DESIGN.md §4.1). */
	private static final String USER_PATH_NO_NAMESPACE = "A path must start at a namespace: w (workspace), o (operations), "
		+ "a (assets), g (agents), j (jobs), s (secrets), h (human-in-the-loop requests), v (venue definitions), "
		+ "x/<adapter> (adapter views), and within a running agent, session or job n, c or t";
	/** Opening of the refusal for a did: path that is not a valid DID URL. */
	public static final String INVALID_DID_URL = "Invalid DID URL: ";

	/**
	 * The refusal for a path that reaches no namespace. Every route that
	 * refuses one builds its message here, so the message can follow the request.
	 *
	 * @param ctx The request being refused, or null if there is none
	 * @return The message for that request
	 */
	public static String noNamespaceMessage(RequestContext ctx) {
		return USER_PATH_NO_NAMESPACE;
	}

	private ParsedUserPath parseUserPath(RequestContext ctx, AString ref) {
		if (ctx == null || ctx.getUserDID() == null) {
			throw new AuthException(USER_PATH_UNAUTHENTICATED);
		}
		if (ref == null || ref.isEmpty()) {
			throw new InvalidInputException(noNamespaceMessage(ctx));
		}

		// The owner is the DID as written (ownerOf); what follows it is a path
		// read as a bare path is, so a name means the same with its owner or without.
		AString ownerDID = ownerOf(ref);
		convex.core.data.Path path;
		if (ownerDID != null) {
			try {
				DIDURL.create(ownerDID.toString());
			} catch (IllegalArgumentException e) {
				throw new InvalidInputException(INVALID_DID_URL + ref + " (" + e.getMessage() + ")", e);
			}
			path = CoviaPath.parse(CapabilityChecker.canonicalResource(ref.toString(), null).substring(ownerDID.toString().length()));
		} else {
			ownerDID = ctx.getUserDID();
			path = CoviaPath.parse(ref.toString());
		}

		if (path.isEmpty()) {
			throw new InvalidInputException(noNamespaceMessage(ctx));
		}
		return new ParsedUserPath(ownerDID, path, Strings.create(ownerDID + CoviaPath.address(path)));
	}

	private UserPathTarget locateUserPath(ParsedUserPath parsed, boolean create) {
		Users users = venueState.users();
		User user = create ? users.ensure(parsed.ownerDID()) : users.user(parsed.ownerDID());
		return new UserPathTarget(parsed.ownerDID(), user, parsed.path(), parsed.resource());
	}

	/** Opening of every refusal to read a referenced path the caller may not read. */
	public static final String READ_DENIED = "Read denied: ";

	/**
	 * The standard read of a reference a caller supplies: {@link #requireReadable}
	 * then {@link #resolvePathUnchecked}.
	 *
	 * @throws covia.exception.AuthException when the caller may not read {@code ref}
	 */
	public ACell resolvePath(AString ref, RequestContext ctx) {
		AString path = expandPath(ref);
		requireReadable(ctx, path);
		return resolvePathUnchecked(path, ctx);
	}

	/**
	 * The read check of {@link #resolvePath}, as {@link #requireMetadataRead}
	 * makes it: a path is read where its data lives, as the component that owns
	 * it allows, and a content-addressed reference as an asset. A remote DID URL
	 * is never read here.
	 *
	 * @throws covia.exception.AuthException when the caller may not read {@code ref}
	 */
	public void requireReadable(RequestContext ctx, AString given) {
		AString ref = expandPath(given);
		if (ref == null) return;
		if (ownerOf(ref) != null && !isLocalDIDResource(ref)) return;
		try {
			requireMetadataRead(ctx, ref);
		} catch (IllegalArgumentException malformed) {
			return;   // navigation rejects the same path
		} catch (covia.exception.AuthException e) {
			throw new covia.exception.AuthException(READ_DENIED + ref + " — " + e.getMessage());
		}
	}

	/**
	 * The read check of a path a request names, read as data
	 * ({@code crud/read}): the component that owns the data there decides,
	 * however the path is written ({@link CoviaAdapter#resolve}). Another
	 * venue's path is read by asking that venue, so here it needs only the
	 * request's own scope. A path that names no place, or starts in a scope the
	 * request does not have, holds nothing to read and passes.
	 *
	 * @throws covia.exception.AuthException when the caller may not read {@code path}
	 */
	public void requirePathRead(RequestContext ctx, AString given) {
		AString path = expandPath(given);
		if (path == null) return;
		if (!(getAdapter("covia") instanceof CoviaAdapter covia)
				|| (ownerOf(path) != null && !isLocalDIDResource(path))) {
			requireResourceAccess(ctx, path, Capability.CRUD_READ);
			return;
		}
		covia.lattice.Access access;
		try {
			access = covia.resolve(ctx, path);
		} catch (WrongScopeException | InvalidInputException nothingThere) {
			return;
		}
		if (access.isValid()) access.require(Capability.CRUD_READ);
	}

	/**
	 * Engine-internal navigation, <b>with no access check</b>: {@code ctx} only
	 * selects whose namespace a bare path means and confers no authority. A
	 * caller MUST apply the protection its read needs first, or read only what
	 * it owns (framework state, the venue's own catalog). A reference a caller
	 * supplies goes through {@link #resolvePath}.
	 *
	 * <p>Pure single-step path navigation. Returns the literal value at the
	 * resolved local lattice cell. Does NOT chase references, follow
	 * indirections, or interpret the value in any way.</p>
	 *
	 * <p>Accepted input forms:</p>
	 * <ul>
	 *   <li>Bare hex hash → asset metadata from CAS</li>
	 *   <li>{@code a/<hash>} or {@code /a/<hash>} → asset metadata from CAS</li>
	 *   <li>Local DID URL with {@code /a/<hash>} path → asset metadata</li>
	 *   <li>Any other path, with or without an owner DID → the value there,
	 *       resolved from the component its request names
	 *       ({@link CoviaAdapter#resolve})</li>
	 * </ul>
	 *
	 * <p>A principal in short form is expanded first ({@link #expandPath}), as
	 * by every reader of a reference here.</p>
	 *
	 * <p>Returns null for unresolvable refs, remote DID URLs, paths that name no
	 * place data could be, paths whose scope the request does not have, and
	 * refs that resolve to nothing. Remote DID URLs are handled by
	 * {@link #resolveAsset(AString, RequestContext)} via definition fetch —
	 * resolvePath itself never touches the network.</p>
	 *
	 * @param ref Reference string
	 * @param ctx Request context: whose namespace a bare path means, not authority
	 * @return Literal value at the resolved location, or null
	 */
	public ACell resolvePathUnchecked(AString given, RequestContext ctx) {
		AString ref = expandPath(given);
		if (ref == null) return null;

		if (ownerOf(ref) != null) {
			// A DID URL — a local asset; remote asset fetch is handled by
			// resolveAsset. Asset catalog refs and user paths share the platform
			// DID-path grammar, so any other DID URL is a path into a user here.
			Asset local = resolveLocalDIDURL(ref, ctx);
			if (local != null) return local.meta();
			try {
				resolveUserPath(ctx, ref, false);
			} catch (AuthException | InvalidInputException | IllegalArgumentException e) {
				return null;
			}
		} else {
			Hash hash = AssetAdapter.parseAssetId(ref);
			if (hash != null) {
				Asset asset = getAsset(hash, ctx);
				return (asset != null) ? asset.meta() : null;
			}
			if (CoviaPath.parse(ref.toString()).isEmpty()) return null;   // names no namespace
		}

		// A lattice path, from the component its request names
		return readLatticePath(ref, ctx);
	}

	/**
	 * The value at a lattice path ({@link CoviaAdapter#resolve}), or null when
	 * nothing is there, when the path names no place data could be, or when it
	 * starts in a scope the request does not have.
	 */
	private ACell readLatticePath(AString ref, RequestContext ctx) {
		CoviaAdapter covia = (CoviaAdapter) getAdapter("covia");
		if (covia == null) return null;
		convex.lattice.ALatticeComponent<?> target;
		try {
			target = covia.locate(ctx, ref);
		} catch (WrongScopeException e) {
			// The one resolution failure that is an absence for a read: the path
			// starts in a scope (an agent, session, job or user) this request does
			// not have, so there is no such path here. Anything else, such as an
			// authority refusal, a store fault or an abnormal navigation bug, is
			// not absence and propagates rather than being masked as "not found" (#175).
			return null;
		}
		return (target == null) ? null : target.cursor().getOrDefault(null);
	}

	/**
	 * Resolves a reference to an Asset. Composes {@link #resolvePath} with
	 * {@link Asset#fromMeta}, plus a definition-fetch branch for remote DID
	 * URLs and a deprecated fallback to the legacy global operation registry.
	 *
	 * <p>Op-invocation paths ({@code grid:run}, agent loop, orchestration
	 * step dispatch) use this function. Read-side ops should use
	 * {@link #resolvePath} instead.</p>
	 *
	 * <p><b>Absence vs failure (#174).</b> Returns {@code null} for a genuine
	 * absence — the reference does not resolve to an asset (locally or, for a
	 * remote {@code did:web} reference, the publisher is reachable but has no
	 * such asset / does not bind the name). It <b>throws</b>
	 * {@link covia.exception.RemoteFetchException} when a remote fetch fails
	 * <em>operationally</em> (venue unreachable, remote error, malformed or refused
	 * venue reference, or metadata that fails the content-addressing check) — a down
	 * venue is not the same as a missing operation. Callers on a single-ref
	 * path let it propagate (invoke → HTTP 502, job-aware adapter → job failure);
	 * aggregate callers that resolve many refs (tool/context assembly) catch it
	 * and degrade visibly.</p>
	 *
	 * <p>The read is checked as by {@link #resolvePath}: naming another user's
	 * definition does not make it readable, nor invocable. A callable's path
	 * is not read: it resolves to the operation that calls the callable, for a
	 * request that may call it, and to nothing otherwise
	 * ({@link CallableAdapter#operation}).</p>
	 *
	 * @param ref Reference string
	 * @param ctx Request context (caller identity for /o/ namespace scoping)
	 * @return Resolved Asset, or null if genuinely not resolvable as an asset
	 * @throws covia.exception.RemoteFetchException on operational remote-fetch failure
	 */
	public Asset resolveAsset(AString ref, RequestContext ctx) {
		return resolveAsset(ref, ctx, true);
	}

	/**
	 * Engine-internal {@link #resolveAsset}, <b>with no access check</b>, as
	 * {@link #resolvePathUnchecked}: {@code ctx} selects a namespace and confers no
	 * authority. A caller MUST apply the protection its read needs first.
	 */
	public Asset resolveAssetUnchecked(AString ref, RequestContext ctx) {
		return resolveAsset(ref, ctx, false);
	}

	/**
	 * {@link #resolveAsset} from what this venue holds, never fetching from
	 * another venue: a remote DID URL resolves only to a definition held here,
	 * and is otherwise null. For lookups that must stay cheap, such as hints.
	 */
	public Asset resolveLocalAsset(AString ref, RequestContext ctx) {
		return resolveAsset(ref, ctx, true, false);
	}

	private Asset resolveAsset(AString ref, RequestContext ctx, boolean checked) {
		return resolveAsset(ref, ctx, checked, true);
	}

	private Asset resolveAsset(AString given, RequestContext ctx, boolean checked, boolean fetch) {
		AString ref = expandPath(given);
		if (ref == null) return null;

		// A callable's path names the operation that calls it, which admits the
		// request rather than reading data, and its answer is final: a callable
		// the request may not call resolves as one that does not exist (CALLABLES.md)
		if (checked && CallableAdapter.isPath(ref)) {
			return (getAdapter(CallableAdapter.NAME) instanceof CallableAdapter callables)
				? callables.operation(ref, ctx, fetch) : null;
		}

		// Remote DID URLs: fetch the content-addressed definition from the
		// publishing venue (hash-verified). The returned Asset carries no
		// venue — execution, if any, is local. See resolveDIDURL.
		if (ownerOf(ref) != null) {
			Asset asset = resolveDIDURL(ref, ctx, checked, fetch);
			if (asset != null) return asset;
			// Fall through — DID URL might be unresolvable but other forms
			// could match (rare; defensive).
		}

		// Pure navigation, then asset interpretation. Only maps that have
		// an "operation" field can be interpreted as callable Assets;
		// other map shapes (and strings, vectors, scalars) resolve as raw
		// data but are not callable as operations.
		ACell value = checked ? resolvePath(ref, ctx) : resolvePathUnchecked(ref, ctx);
		if (value instanceof AMap) {
			@SuppressWarnings("unchecked")
			AMap<AString, ACell> map = (AMap<AString, ACell>) value;
			if (map.get(Fields.OPERATION) != null) {
				return Asset.fromMeta(map);
			}
		}

		return null;
	}

	/**
	 * Resolves a DID URL to a local Asset only — returns null if we hold no
	 * copy. Used by {@link #resolvePath}, which never touches the network.
	 * Remote definition FETCH happens only on the invocation path, via
	 * {@link #resolveAsset} → {@link #resolveDIDURL}.
	 */
	private Asset resolveLocalDIDURL(AString ref, RequestContext ctx) {
		AssetRef r = parseAssetRef(ref);
		if (r == null) return null;
		if (r.hash() != null) return lookupLocalAsset(r);

		// A fully-qualified name owned by this venue is the same local binding as
		// its relative v/... form. Previously all named DID refs were treated as
		// remote, which made did:key:<this-venue>/v/... impossible to resolve and
		// made a did:web self-reference perform an unnecessary network fetch.
		if (!isVenueIdentity(r.didString())) return null;
		ACell value = resolvePathUnchecked(Strings.create(r.name()), ctx);
		return (value instanceof AMap) ? Asset.fromMeta(value) : null;
	}

	/** Whether a DID names this venue, including its discoverable did:web alias. */
	private boolean isVenueIdentity(String did) {
		if (getDIDString().toString().equals(did)) return true;
		AString web = webDID;
		return web != null && web.toString().equals(did);
	}

	/**
	 * Resolves a reference to an Asset (internal use, no caller identity).
	 *
	 * @param ref Reference string
	 * @return Resolved Asset, or null if not resolvable
	 */
	public Asset resolveAsset(AString ref) {
		return resolveAssetUnchecked(ref, venueContext());
	}

	/**
	 * A parsed DID URL asset reference. Two kinds, same semantics
	 * (references denote definitions, never execution sites), different
	 * verification:
	 * <ul>
	 *   <li><b>Hash</b> ({@code did:…/a/<hash>}) — self-verifying: the
	 *       hash IS the identity, any copy from anywhere is authoritative.</li>
	 *   <li><b>Named</b> ({@code did:…/v/ops/<…>}) — a mutable catalog
	 *       binding maintained by the named principal; resolving it means
	 *       taking the publisher's word for the name → hash binding (the
	 *       definition itself is still hash-verified on fetch).</li>
	 * </ul>
	 * Exactly one of {@code hash} / {@code name} is non-null. The DID is
	 * {@link #ownerOf the owner as written}, as user records are keyed, so
	 * the read looks in the store its access check was made against.
	 */
	private record AssetRef(String didString, String method, Hash hash, String name) {}

	/**
	 * Parses a DID URL reference with an {@code /a/<hash>} (hash) or
	 * {@code /v/…} (named catalog) path. Returns null for any other shape.
	 */
	private AssetRef parseAssetRef(AString ref) {
		AString owner = ownerOf(ref);
		if (owner == null) return null;
		String method;
		try {
			method = DIDURL.create(owner.toString()).getDID().getMethod();
		} catch (IllegalArgumentException e) {
			return null;
		}
		Hash hash = AssetAdapter.parseAssetId(ref);
		if (hash != null) return new AssetRef(owner.toString(), method, hash, null);
		String path = CapabilityChecker.canonicalResource(ref.toString(), null).substring(owner.toString().length());
		return path.startsWith("/v/") ? new AssetRef(owner.toString(), method, null, path.substring(1)) : null;
	}

	/** Looks up a parsed asset reference in exactly the named DID's store. */
	private Asset lookupLocalAsset(AssetRef r) {
		AVector<?> rec = getAssetRecord(r.hash(), Strings.create(r.didString()));
		if (rec == null) return null;
		AString metaString = RT.ensureString(rec.get(AssetStore.POS_JSON));
		return (metaString != null) ? Asset.create(r.hash(), metaString) : null;
	}

	/**
	 * Resolves a {@code did:…/a/<hash>} reference: local copy if we hold
	 * one, else a hash-verified fetch from the publishing venue.
	 *
	 * <p>A reference names a DEFINITION, never an execution site. The DID
	 * prefix says where the content-addressed metadata can be fetched from;
	 * anything subsequently invoked with it executes locally, as an ordinary
	 * local job. Cross-venue EXECUTION is always explicit: grid:run /
	 * grid:invoke with a venue argument.</p>
	 *
	 * <p>{@link Grid#connect} currently only handles {@code did:web:}; for
	 * DID methods we cannot fetch from — including {@code did:key} — a
	 * local miss is simply "not found", so callers can fall through to
	 * other resolution forms or surface a clean error.</p>
	 */
	private Asset resolveDIDURL(AString ref, RequestContext ctx) {
		return resolveDIDURL(ref, ctx, true, true);
	}

	/** {@code fetch} false resolves only a definition held here. */
	private Asset resolveDIDURL(AString ref, RequestContext ctx, boolean checked, boolean fetch) {
		AssetRef r = parseAssetRef(ref);
		if (r == null) return null;
		if (r.name() != null) {
			// Named refs are publisher-scoped bindings — OUR v/ops/x is not
			// THEIR v/ops/x, so there is no local-copy shortcut. A name this
			// venue hosts is looked up here, by resolvePath (resolveLocalDIDURL).
			return (fetch && fetchedRemotely(r))
				? fetchRemoteNamedAsset(ctx, r.didString(), r.name()) : null;
		}
		Asset local = lookupLocalAsset(r);
		if (local != null) {
			// Definition resolution precedes adapter dispatch, so it must enforce
			// the private /a/ read itself, as any read of an asset's metadata, so
			// a/<hash> and its DID URL need the same. A later invoke capability is
			// a separate right and cannot retroactively authorise this lookup.
			if (checked) requireMetadataRead(ctx, ref);
			return local;
		}
		return (fetch && fetchedRemotely(r)) ? fetchRemoteAsset(ctx, r.didString(), r.hash()) : null;
	}

	/**
	 * Whether what {@code r} names is fetched from its owner's venue rather
	 * than looked up here. An owner this venue hosts ({@link #isHosted}) is
	 * looked up in this venue's state alone, found or not, and never over the
	 * network; another owner is fetched from only if it has an address, which
	 * only a did:web does.
	 */
	private boolean fetchedRemotely(AssetRef r) {
		return "web".equals(r.method()) && isRemote(Strings.create(r.didString()));
	}

	/**
	 * Whether {@code ref} names a definition held on another venue, which
	 * {@link #resolveAsset} fetches from there whenever this venue holds no
	 * copy: an asset or catalog reference ({@link #parseAssetRef}) whose owner
	 * is remote ({@link #isRemote}) and can be fetched from. Nothing is
	 * resolved or fetched to answer.
	 */
	public boolean isRemoteDefinition(AString ref) {
		AssetRef r = parseAssetRef(ref);
		return r != null && fetchedRemotely(r);
	}

	/**
	 * Fetches a content-addressed asset definition from a remote venue.
	 *
	 * <p>Content addressing is the trust boundary: the fetched metadata must
	 * hash to the requested id, so the remote venue is purely an availability
	 * provider — it cannot substitute a different definition. The returned
	 * Asset carries no venue: holding a definition implies nothing about
	 * where it executes.</p>
	 *
	 * @param venueConn Remote venue connection string (did:web or URL)
	 * @param id Asset id (CAD3 value hash of the metadata)
	 * @return Verified Asset with metadata, or null if the asset is genuinely
	 *         absent (the venue is reachable but holds no such asset)
	 * @throws covia.exception.RemoteFetchException if the venue is unreachable,
	 *         returns an error, the connection string is malformed or refused,
	 *         or the returned metadata fails the content-addressing check (#174)
	 */
	/**
	 * Fetched remote definitions, keyed by content hash. Definitions are
	 * immutable by construction, so entries can never go stale — the cache
	 * trades repeat network round-trips for nothing. Memory-only and
	 * transient: this is NOT adoption (pin is), just plumbing. The crude
	 * size cap guards against unbounded growth from unique-hash traffic;
	 * clearing it costs only re-fetches.
	 */
	private final java.util.concurrent.ConcurrentHashMap<Hash, AString> definitionCache =
		new java.util.concurrent.ConcurrentHashMap<>();
	private static final int DEFINITION_CACHE_MAX = 1000;

	private Asset cachedDefinition(Hash id) {
		AString meta = definitionCache.get(id);
		return (meta == null) ? null : Asset.create(id, meta);
	}

	private void cacheDefinition(Asset fetched) {
		if (fetched == null) return;
		if (definitionCache.size() >= DEFINITION_CACHE_MAX) definitionCache.clear();
		definitionCache.put(fetched.getID(), fetched.getMetadata());
	}

	/**
	 * The publisher a remote fetch for {@code ctx} dials, anonymously and through
	 * {@link #connectVenue(RequestContext, String, VenueAuth)}. Without the http
	 * adapter every guarded target is refused, as a fetch failure like any other.
	 */
	private Venue publisherVenue(RequestContext ctx, String venueConn) {
		try {
			return connectVenue(ctx, venueConn, VenueAuth.none());
		} catch (InvalidInputException | ConfigurationException
				| IllegalArgumentException | IllegalStateException e) {
			throw RemoteFetchException.invalidVenue(venueConn, e);
		}
	}

	/**
	 * Fetches an asset definition from a remote venue for {@code ctx}, verified
	 * against its hash. See {@link #fetchRemoteAsset(Venue, Hash)}.
	 *
	 * @param ctx The caller whose reference names the publisher
	 */
	public Asset fetchRemoteAsset(RequestContext ctx, String venueConn, Hash id) {
		// Cache first: the hash IS the identity, so for a definition we
		// already hold the connection string is irrelevant — a venue in a
		// reference is a retrieval hint, not part of the name.
		Asset cached = cachedDefinition(id);
		if (cached != null) return cached;

		Venue remote = publisherVenue(ctx, venueConn);
		Asset fetched = fetchRemoteAsset(remote, id);   // throws on unreachable/integrity; null on a genuine 404
		cacheDefinition(fetched);
		return fetched;
	}

	/**
	 * Fetches a named catalog operation from a remote venue. Two steps:
	 * resolve the name to an asset id AT THE PUBLISHER (names are mutable
	 * bindings — this is the one step taken on the namer's word), then
	 * fetch the definition itself hash-verified via
	 * {@link #fetchRemoteAsset(Venue, Hash)}.
	 *
	 * <p>Transient like all fetches: nothing is stored locally. The
	 * binding's resolved hash survives as provenance in whatever job
	 * record an invocation creates (the job's op field records the hash
	 * the name resolved to at invoke time).</p>
	 *
	 * @param ctx The caller whose reference names the publisher
	 * @param venueConn Remote venue connection string (did:web or URL)
	 * @param name Catalog operation name, e.g. "v/ops/json/merge"
	 * @return Verified Asset with metadata, or null if the venue is reachable
	 *         but does not bind the name (a genuine absence)
	 * @throws covia.exception.RemoteFetchException if the venue is unreachable,
	 *         returns an error, or the connection string is malformed or refused (#174)
	 */
	public Asset fetchRemoteNamedAsset(RequestContext ctx, String venueConn, String name) {
		Venue remote = publisherVenue(ctx, venueConn);
		// Resolve the name to an id AT THE PUBLISHER. An operational failure here
		// (venue down / error) is a real error naming the venue — NOT "operation
		// not found". A reachable venue that simply does not bind the name
		// returns a null id — that is a genuine absence.
		Hash id;
		try {
			id = remote.getOperationId(name);   // the BINDING is never cached (names are mutable)
		} catch (IOException | RuntimeException e) {
			if (e instanceof RemoteFetchException rfe) throw rfe;
			log.warn("Remote named fetch failed for {} at {}: {}", name, venueConn, e.toString());
			throw RemoteFetchException.fetchFailed(venueConn, "operation '" + name + "'", e);
		}
		if (id == null) return null;   // genuine absence: the venue does not bind this name
		Asset cached = cachedDefinition(id);
		if (cached != null) return cached;
		Asset fetched = fetchRemoteAsset(remote, id);   // throws on unreachable/integrity; null on 404
		cacheDefinition(fetched);
		return fetched;
	}

	/**
	 * Fetches the binary content of a remote asset reference, for adoption
	 * by {@code asset:pin}. Returns null when there is genuinely nothing to
	 * fetch: the reference is not a fetchable remote ref ({@link #isRemoteDefinition}), the asset/name is
	 * absent, or the metadata declares no content. When the metadata declares
	 * a sha256, the fetched bytes are verified against it — substituted content
	 * throws rather than being adopted. Operational failures (venue unreachable,
	 * error, malformed or refused reference) also throw (#174).
	 *
	 * @param ctx The caller whose reference names the publisher
	 * @param ref Remote DID URL reference (hash or named form)
	 * @return Content blob, or null if there is genuinely none to fetch
	 * @throws covia.exception.RemoteFetchException on operational fetch failure
	 *         or a content sha256 mismatch (#174)
	 */
	public ACell fetchRemoteContent(RequestContext ctx, AString ref) {
		AssetRef r = parseAssetRef(ref);
		if (r == null || !fetchedRemotely(r)) return null;   // not a fetchable remote ref
		Venue remote = publisherVenue(ctx, r.didString());
		try {
			Hash id = (r.hash() != null) ? r.hash() : remote.getOperationId(r.name());
			if (id == null) return null;   // genuine absence: name not bound

			Asset def = cachedDefinition(id);
			if (def == null) def = fetchRemoteAsset(remote, id);   // throws / null=404
			if (def == null) return null;
			ACell contentMeta = RT.getIn(def.meta(), Fields.CONTENT);
			if (contentMeta == null) return null;   // metadata declares no content — genuine

			// HTTP federation names the publisher's explicit venue catalog; a bare
			// hash on the normal user API would instead mean the remote caller's /a/.
			AContent content;
			if (remote instanceof VenueHTTP http) {
				content = http.getVenueContent(id).join();
			} else {
				Asset handle = Asset.create(id, def.getMetadata());
				handle.setVenue(remote);
				content = handle.getContent();
			}
			if (content == null) return null;
			// Interim (covia#629): the fetched content is held in memory, flat, to
			// check its hash. With Convex's streaming blob writer and reader
			// (Convex-Dev/convex#790) it would stream into the store, hashed as
			// it arrives.
			ABlob blob = content.getBlob().toFlatBlob();

			ACell declared = RT.getIn(contentMeta, Fields.SHA256);
			if (declared != null) {
				Hash sha = Hashing.sha256(blob.getBytes());
				if (!sha.toHexString().equals(declared.toString())) {
					throw RemoteFetchException.integrity(r.didString(), "content of " + id);
				}
			}
			return blob;
		} catch (RemoteFetchException e) {
			throw e;   // already meaningful (from fetchRemoteAsset or the integrity check)
		} catch (IOException | RuntimeException e) {
			log.warn("Remote content fetch failed for {} at {}: {}", ref, r.didString(), e.toString());
			throw RemoteFetchException.fetchFailed(r.didString(), ref, e);
		}
	}

	/**
	 * Fetches and verifies an asset definition from an already-connected
	 * remote venue. See {@link #fetchRemoteAsset(RequestContext, String, Hash)}.
	 *
	 * @param remote Remote venue
	 * @param id Asset id (CAD3 value hash of the metadata)
	 * @return Verified Asset with metadata, or null if the remote is reachable
	 *         but holds no such asset (a genuine absence)
	 * @throws covia.exception.RemoteFetchException if the remote is unreachable,
	 *         errors, or returns metadata that does not hash to {@code id} (#174)
	 */
	/** Best-effort human label for a venue in an error message — never throws
	 *  (a label must not be able to crash a fetch). */
	private static String venueLabel(Venue v) {
		try {
			Object did = v.getDID();
			if (did != null) return did.toString();
		} catch (RuntimeException ignored) { /* stub / unusable identity */ }
		return String.valueOf(v);
	}

	public Asset fetchRemoteAsset(Venue remote, Hash id) {
		String venue = venueLabel(remote);
		try {
			Asset fetched = (remote instanceof VenueHTTP http)
				? http.getVenueAsset(id) : remote.getAsset(id);
			if (fetched == null) return null;   // genuine absence: the remote answered but has no such asset
			// getID() recomputes the CAD3 hash from the returned metadata —
			// equality with the requested id IS the integrity check. (Also
			// throws on unparseable metadata, caught below and treated as a
			// failed fetch — the remote returned data we cannot verify.)
			if (!id.equals(fetched.getID())) {
				throw RemoteFetchException.integrity(venue, id);
			}
			return Asset.create(id, fetched.getMetadata());
		} catch (RemoteFetchException e) {
			throw e;
		} catch (IOException | RuntimeException e) {
			log.warn("Remote asset fetch failed for {} at {}: {}", id, venue, e.toString());
			throw RemoteFetchException.fetchFailed(venue, id, e);
		}
	}

	/**
	 * Resolves a reference to a local Hash. Does not handle remote DIDs.
	 * Use {@link #resolveAsset(AString, RequestContext)} for full resolution
	 * including remote dispatch.
	 *
	 * @param ref Reference string
	 * @return Local Hash, or null if not resolvable
	 */
	public Hash resolveHash(String ref) {
		return resolveHash(Strings.create(ref));
	}

	public Hash resolveHash(AString ref) {
		if (ref == null) return null;

		Hash h = AssetAdapter.parseAssetId(ref);
		if (h != null) return h;
		if (ownerOf(ref) != null) return null;   // local only — no remote dispatch

		// Catalog path or other resolvable form — go through resolveAsset
		// to get the canonical hash from the resolved asset metadata.
		Asset asset = resolveAsset(ref);
		return (asset != null) ? asset.getID() : null;
	}

	/**
	 * Gets a content stream for the given asset
	 * @param meta Metadata of asset
	 * @return Content stream, or null if not available / does not exist
	 */
	public InputStream getContentStream(AMap<AString,ACell> meta) throws IOException {
		AContent c = contentFromMeta(meta);
		return (c == null) ? null : c.getInputStream();
	}

	/**
	 * Content derivable from metadata <em>alone</em>: {@code content.inline} bytes
	 * (embedded in the metadata, so covered by the asset identity hash) or a
	 * {@code content.sha256} blob from the global content store (the
	 * {@code PUT /content} upload path). No asset record ({@code POS_CONTENT}) or
	 * caller authority ({@code content.dlfs}) is needed.
	 *
	 * <p>This helper is deliberately limited to forms that require no caller
	 * authority. The universal path uses {@link #resolveContentBlock} for the
	 * complete standard descriptor, including generic references.</p>
	 *
	 * @return the content, or {@code null} when the metadata declares neither form
	 */
	private AContent contentFromMeta(AMap<AString,ACell> meta) throws IOException {
		if (meta == null) return null;
		AString inline = RT.ensureString(RT.getIn(meta, Fields.CONTENT, Fields.INLINE));
		if (inline != null) {
			return covia.grid.impl.BlobContent.of(convex.core.data.Blob.wrap(
				inline.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
		}
		Hash contentHash = Hash.parse(RT.ensureString(RT.getIn(meta, Fields.CONTENT, Fields.SHA256)));
		if (contentHash != null) return contentStorage.getContent(contentHash);
		return null;
	}

	/**
	 * Gets a content stream for the given asset
	 * @param meta Metadata of asset
	 * @return Content, or null if not available / does not exist
	 */
	public AContent getContent(AMap<AString,ACell> meta) throws IOException {
		return contentFromMeta(meta);
	}


	/**
	 * Gets a content stream for the given asset ID
	 * @param assetID Asset ID
	 * @return Content stream, or null if not available / does not exist
	 */
	public AContent getContent(Hash assetID) throws IOException {
		AMap<AString,ACell> meta=this.getMetaValue(assetID);
		return getContent(meta);
	}

	/**
	 * Gets the content for the given Asset
	 * @param asset Asset with metadata
	 * @return Content, or null if not available / does not exist
	 */
	public AContent getContent(Asset asset) throws IOException {
		return getContent(asset.meta());
	}

	/**
	 * Gets a content stream for the given Asset
	 * @param asset Asset with metadata
	 * @return Content stream, or null if not available / does not exist
	 */
	public InputStream getContentStream(Asset asset) throws IOException {
		return getContentStream(asset.meta());
	}

	// ========== Reference-addressed content (get/put across storage mechanisms) ==========

	/**
	 * Resolves a reference to content across every storage mechanism, under the
	 * caller's authority. Adapter-registered {@link covia.venue.storage.ContentProvider}s
	 * are consulted first (alternative stores like DLFS drives — each enforces
	 * its own access checks); then the content-addressed store: a hash-form
	 * asset ref ({@code a/<hash>}, bare hex, DID URL), a lattice path resolving
	 * to asset metadata or a reference string (followed one hop), or a raw blob
	 * value. Returns null when nothing content-bearing is found; throws when a
	 * provider recognises the ref but denies or cannot read it.
	 *
	 * @param ref a content reference in any supported form
	 * @param ctx the caller's request context (authority for all resolution)
	 * @return resolved content + declared content type, or null
	 */
	public covia.venue.storage.ContentProvider.Resolved resolveContent(
			AString ref, RequestContext ctx) throws IOException {
		return resolveContent(ref, ctx, new HashSet<>());
	}

	private covia.venue.storage.ContentProvider.Resolved resolveContent(
			AString given, RequestContext ctx, Set<String> resolving) throws IOException {
		AString ref = expandPath(given);
		if (ref == null) return null;
		String refString = ref.toString();
		if (resolving.size() >= 32) {
			throw new InvalidInputException("Content reference chain exceeds 32 hops at: " + refString);
		}
		if (!resolving.add(refString)) {
			throw new InvalidInputException("Cyclic content reference: " + refString);
		}
		try {

		// Alternative storage mechanisms (e.g. DLFS drive paths).
		covia.venue.storage.ContentProvider.Resolved provided = providerContent(ref, ctx);
		if (provided != null) return provided;

		// Everything below is asset/lattice content. Providers above own their
		// namespace and enforce the native ability for it (for example crud/read on
		// file:// and dlfs/); imposing asset/read on those references would make the
		// same file behave differently through the content API and its native op.
		// An asset is read as an asset; a path into the lattice is read as data
		// where it lives, and what it holds is then resolved as content.
		if (covia.adapter.AssetAdapter.parseAssetId(ref) != null
				|| (ownerOf(ref) != null && !isLocalDIDResource(ref))) {
			requireResourceAccess(ctx, ref, Abilities.ASSET_READ);
		} else {
			requirePathRead(ctx, ref);
		}

		// An explicit remote DID URL is a fetch address, just as it is for asset
		// metadata. Keep the fetch transient: asset:pin remains the operation that
		// adopts metadata + bytes into the caller's local CAS. did:key references
		// with no locally held owner cannot be fetched and resolve as absent.
		if (ownerOf(ref) != null && !isLocalDIDResource(ref)) {
			Asset remoteAsset = resolveDIDURL(ref, ctx);
			if (remoteAsset == null) return null;
			ACell remoteContent = fetchRemoteContent(ctx, ref);
			if (remoteContent instanceof convex.core.data.ABlob b) {
				return new covia.venue.storage.ContentProvider.Resolved(
					covia.grid.impl.BlobContent.of(b), declaredContentType(remoteAsset.meta()));
			}
			return null;
		}

		// Content-addressed store: locate the CAS record. Hash-form refs name it
		// directly; other refs resolve first (a lattice slot may hold a reference
		// string — followed one hop — asset metadata, or a raw blob). A metadata
		// map with no CAS record (e.g. hand-written in a workspace) still serves
		// its metadata-DECLARED content (content.inline / content.dlfs below).
		AVector<?> record = null;
		ACell meta = null;
		Hash hash = covia.adapter.AssetAdapter.parseAssetId(ref);
		if (hash != null) {
			AString owner = requireLocalAccess(ctx, ref, Abilities.ASSET_READ);
			record = getAssetRecord(hash, owner);
			if (record != null) meta = record.get(AssetStore.POS_META);
		} else {
			// Checked above: content reads take asset/read on the reference.
			ACell value = resolvePathUnchecked(ref, ctx);
			if (value instanceof AString s) {
				// A lattice binding may point at any content reference, not just an
				// asset hash. Re-enter the universal resolver so file://, DLFS, DID,
				// workspace and future provider references all compose uniformly.
				return resolveContent(s, ctx, resolving);
			} else if (value instanceof AMap) {
				RequestContext recordContext = isVenuePath(ref) ? venueContext() : ctx;
				record = getAssetRecord(((AMap<?, ?>) value).getHash(), recordContext);
				meta = (record != null) ? record.get(AssetStore.POS_META) : value;
			} else if (value instanceof convex.core.data.ABlob b) {
				return new covia.venue.storage.ContentProvider.Resolved(
					covia.grid.impl.BlobContent.of(b), null);
			}
		}
		if (meta == null) return null;
		String contentType = declaredContentType(meta);
		if (record != null) {
			ACell content = record.get(AssetStore.POS_CONTENT);
			if (content instanceof convex.core.data.ABlob b) {
				return new covia.venue.storage.ContentProvider.Resolved(
					covia.grid.impl.BlobContent.of(b), contentType);
			}
		}

		// Asset metadata and file create operations use this exact same content
		// descriptor resolver. The canonical pointer is content.ref; content.dlfs
		// remains a compatibility alias for existing metadata.
		AMap<AString,ACell> metaMap = RT.ensureMap(meta);
		covia.venue.storage.ContentProvider.Resolved declared = resolveContentBlock(
			metaMap != null ? metaMap.get(Fields.CONTENT) : null, ctx, resolving);
		if (declared != null && contentType != null
				&& !contentType.equals(declared.contentType())) {
			return new covia.venue.storage.ContentProvider.Resolved(
				declared.content(), contentType);
		}
		return declared;
		} finally {
			resolving.remove(refString);
		}
	}

	/**
	 * Resolves the standard asset {@code content} descriptor. The same method is
	 * used when serving asset metadata and when a file-style create operation
	 * consumes a descriptor, keeping all content forms identical at both seams.
	 *
	 * <p>Supported locators are {@code inline} (UTF-8 text), {@code ref} (any
	 * universally resolvable content reference), and {@code sha256} (a blob in
	 * the content-addressed store). The historical {@code dlfs} pointer is an
	 * alias for {@code ref}. A sha256 alongside inline/ref is an integrity pin.</p>
	 */
	public covia.venue.storage.ContentProvider.Resolved resolveContentBlock(
			ACell block, RequestContext ctx) throws IOException {
		return resolveContentBlock(block, ctx, new HashSet<>());
	}

	@SuppressWarnings("unchecked")
	private covia.venue.storage.ContentProvider.Resolved resolveContentBlock(
			ACell block, RequestContext ctx, Set<String> resolving) throws IOException {
		if (block == null) return null;
		if (!(block instanceof AMap<?, ?>)) {
			throw new InvalidInputException("content must be an object");
		}
		AMap<AString, ACell> descriptor = (AMap<AString, ACell>) block;
		AString inline = descriptorString(descriptor, Fields.INLINE);
		AString ref = descriptorString(descriptor, Fields.REF);
		AString dlfs = descriptorString(descriptor, Strings.intern("dlfs"));
		if (ref != null && dlfs != null && !ref.equals(dlfs)) {
			throw new InvalidInputException("content.ref conflicts with legacy content.dlfs");
		}
		if (ref == null) ref = dlfs;
		if (inline != null && ref != null) {
			throw new InvalidInputException("content must specify only one of inline or ref");
		}

		AString shaString = descriptorString(descriptor, Fields.SHA256);
		Hash declaredHash = null;
		if (shaString != null) {
			declaredHash = Hash.parse(shaString);
			if (declaredHash == null) {
				throw new InvalidInputException("content.sha256 must be a valid SHA-256 hash");
			}
		}
		AString typeString = descriptorString(descriptor, Fields.CONTENT_TYPE);
		String declaredType = typeString != null ? typeString.toString() : null;

		covia.venue.storage.ContentProvider.Resolved resolved;
		String source;
		if (inline != null) {
			resolved = new covia.venue.storage.ContentProvider.Resolved(
				covia.grid.impl.BlobContent.of(Blob.wrap(
					inline.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))),
				declaredType);
			source = "inline content";
		} else if (ref != null) {
			resolved = resolveContent(ref, ctx, resolving);
			if (resolved == null) {
				throw new NotFoundException("No content at ref: " + ref, ref.toString());
			}
			source = "content at '" + ref + "'";
		} else if (declaredHash != null) {
			AContent stored = contentStorage.getContent(declaredHash);
			if (stored == null) return null;
			resolved = new covia.venue.storage.ContentProvider.Resolved(stored, declaredType);
			source = "content store blob " + declaredHash;
		} else {
			return null;
		}

		if (declaredHash != null && (inline != null || ref != null)) {
			// Interim (covia#629): checked by reading the content into memory.
			// Convex's streaming reader (Convex-Dev/convex#790) would let it be
			// hashed as it streams.
			ABlob bytes = resolved.content().getBlob();
			Hash actual = Hashing.sha256(bytes.getBytes());
			if (!actual.equals(declaredHash)) {
				// The declared hash does not describe the content it names.
				throw new InvalidInputException("Content hash mismatch for " + source
					+ ": expected " + declaredHash + ", got " + actual);
			}
			resolved = new covia.venue.storage.ContentProvider.Resolved(
				covia.grid.impl.BlobContent.of(bytes), resolved.contentType());
		}

		String effectiveType = declaredType != null ? declaredType : resolved.contentType();
		if (effectiveType != null && !effectiveType.equals(resolved.contentType())) {
			return new covia.venue.storage.ContentProvider.Resolved(
				resolved.content(), effectiveType);
		}
		return resolved;
	}

	private static AString descriptorString(AMap<AString, ACell> descriptor,
			AString field) {
		if (!descriptor.containsKey(field)) return null;
		AString value = RT.ensureString(descriptor.get(field));
		if (value == null) {
			throw new InvalidInputException("content." + field + " must be a string");
		}
		return value;
	}

	/** Declared MIME type: content.contentType is canonical; the historical
	 * top-level contentType remains a compatibility fallback. */
	private static String declaredContentType(ACell meta) {
		AString nested = RT.ensureString(RT.getIn(meta, Fields.CONTENT, Fields.CONTENT_TYPE));
		if (nested != null) return nested.toString();
		AString legacy = RT.ensureString(RT.getIn(meta, Fields.CONTENT_TYPE));
		return (legacy != null) ? legacy.toString() : null;
	}

	private static boolean isVenuePath(AString ref) {
		if (ref == null) return false;
		String s = ref.toString();
		return s.startsWith("v/") || s.startsWith("/v/");
	}

	/** Consults adapter-registered content providers for a reference; null when
	 *  none recognises its shape. */
	private covia.venue.storage.ContentProvider.Resolved providerContent(
			AString ref, RequestContext ctx) throws IOException {
		for (AAdapter a : adapters.values()) {
			if (a instanceof covia.venue.storage.ContentProvider p) {
				covia.venue.storage.ContentProvider.Resolved r = p.getContent(ref, ctx);
				if (r != null) return r;
			}
		}
		return null;
	}

	/**
	 * Stores content at a reference via an adapter-registered
	 * {@link covia.venue.storage.ContentProvider} (e.g. a DLFS drive path) —
	 * the write half of reference-addressed content. Returns false when no
	 * provider recognises the reference (content-addressed storage stays
	 * hash-keyed via the asset store paths). Providers enforce their own
	 * access checks and throw on denial.
	 */
	public boolean putContent(AString ref, InputStream data, String contentType,
			RequestContext ctx) throws IOException {
		if (ref == null) return false;
		for (AAdapter a : adapters.values()) {
			if (a instanceof covia.venue.storage.ContentProvider p) {
				if (p.putContent(ref, data, contentType, ctx)) return true;
			}
		}
		return false;
	}

	/** Create-only counterpart of reference-addressed putContent; provider write checks still apply. */
	public boolean createContent(AString ref, InputStream data, String contentType,
			RequestContext ctx) throws IOException {
		if (ref == null) return false;
		for (AAdapter a : adapters.values()) {
			if (a instanceof covia.venue.storage.ContentProvider p) {
				if (p.createContent(ref, data, contentType, ctx)) return true;
			}
		}
		return false;
	}

	/**
	 * Puts content for the given Asset
	 * @param asset Asset with metadata specifying expected content hash
	 * @param is Input stream of content data
	 * @return Hash of verified stored content
	 */
	public Hash putContent(Asset asset, InputStream is) throws IOException {
		return putContent(asset.meta(), is);
	}

	public Hash putContent(Hash assetID, InputStream is) throws IOException {
		AMap<AString, ACell> meta = getMetaValue(assetID);
		if (meta==null) throw new InvalidInputException("No metadata");
		return putContent(meta,is);
	}

	public Hash putContent(AMap<AString, ACell> meta, InputStream is) throws IOException {
		if (meta==null) throw new InvalidInputException("No metadata");
		AMap<AString,ACell> content=RT.ensureMap(meta.get(Fields.CONTENT));
		if (content==null) throw new InvalidInputException("Metadata does not have content object specified");
		Hash expectedHash=Hash.parse(RT.ensureString(content.get(Fields.SHA256)));
		if (expectedHash==null) {
			throw new InvalidInputException("Metadata does not have valid content hash");
		}

		// The storage checks the SHA-256 as the content streams in and stores
		// nothing that does not match; the size limit is enforced as it reads.
		long maxSize = config.getMaxContentSize();
		try {
			contentStorage.storeVerified(expectedHash, new SizeLimitedStream(is, maxSize));
		} catch (ContentTooLarge e) {
			throw new InvalidInputException(CONTENT_TOO_LARGE + maxSize + " bytes");
		} catch (IllegalArgumentException e) {
			// The storage refuses content that does not match its hash (ContentStorage.HASH_MISMATCH)
			throw new InvalidInputException(e.getMessage(), e);
		}
		log.debug("Stored content with SHA256: "+expectedHash);
		return expectedHash;
	}

	/** Refusal for an upload larger than the venue's {@code maxContentSize}. */
	public static final String CONTENT_TOO_LARGE = "Content exceeds maximum size of ";

	/** Raised by {@link SizeLimitedStream} when its limit is passed. */
	private static final class ContentTooLarge extends IOException {
		private static final long serialVersionUID = 1L;
	}

	/** Passes a stream through, failing with {@link ContentTooLarge} once more than {@code limit} bytes are read. */
	private static final class SizeLimitedStream extends java.io.FilterInputStream {
		private long remaining;

		SizeLimitedStream(InputStream in, long limit) {
			super(in);
			this.remaining = limit;
		}

		@Override
		public int read() throws IOException {
			int b = super.read();
			if (b >= 0) count(1);
			return b;
		}

		@Override
		public int read(byte[] buf, int off, int len) throws IOException {
			int n = super.read(buf, off, len);
			if (n > 0) count(n);
			return n;
		}

		private void count(int n) throws ContentTooLarge {
			remaining -= n;
			if (remaining < 0) throw new ContentTooLarge();
		}
	}

	private static final AMap<AString,ACell> STATUS_MAP=Maps.of(Fields.STATUS,Fields.OK);

	public AMap<AString,ACell> getStatus() {
		AMap<AString,ACell> status=STATUS_MAP;
		status=status.assoc(Fields.TS, currentTimestamp());
		status=status.assoc(Fields.DID, getDIDString());

		AString name=getName();
		if (name!=null) {
			status=status.assoc(Fields.NAME, name);
		}

		// Build version so operators can detect version drift across venues.
		// jarVersion() prefers the venue's own Maven descriptor, then the jar
		// manifest's Implementation-Version, else "dev" — never null. See #139, #420.
		status=status.assoc(Fields.VERSION, Strings.create(jarVersion()));
		status=status.assoc(Fields.VENUE_VERSION, CVMLong.create(VenueState.CURRENT_VERSION));
		status=status.assoc(Fields.UCAN_PROFILE, UCAN.VERSION);
		status=status.assoc(Fields.TIMEZONE, Strings.create(timeZone().getId()));

		return status;
	}

	/** The venue's time zone ({@link Config#getTimeZone}). */
	public java.time.ZoneId timeZone() {
		return config.getTimeZone();
	}

	/**
	 * The zone a date is shown in for {@code userDID} and their agents: the
	 * user's own {@code timezone} setting when it names a zone, else the
	 * venue's ({@link #timeZone}).
	 */
	public java.time.ZoneId timeZoneOf(AString userDID) {
		User user = (userDID != null) ? getVenueState().users().user(userDID) : null;
		java.time.ZoneId own = (user != null) ? TimeZones.parse(user.config().get(Fields.TIMEZONE)) : null;
		return (own != null) ? own : timeZone();
	}

	/**
	 * Get the Config instance for this engine.
	 * @return Config instance with typed accessors
	 */
	public Config config() {
		return config;
	}

	/**
	 * Get the AccessControl instance for this engine.
	 * @return AccessControl instance
	 */
	public AccessControl getAccessControl() {
		return accessControl;
	}

	public DID getDID() {
		return did;
	}

	/**
	 * Returns a {@link RequestContext} bound to the venue's own DID — the
	 * caller is the venue itself. Used by engine-startup code (asset
	 * materialisation, /v/ writes, recovery) and any other code path where
	 * trust is established by being inside the venue runtime.
	 *
	 * <p>This replaces the older {@code RequestContext.INTERNAL} pattern,
	 * which used a no-DID context with an {@code internal} flag. The flag
	 * conflated "trusted code path" with "venue is the caller" and depended
	 * on every reader checking the flag explicitly. Naming the venue as the
	 * caller removes the special case — the cap check, ownership check,
	 * and all auth paths just work against the venue's DID directly.</p>
	 */
	public RequestContext venueContext() {
		return context(getDIDString());
	}

	/**
	 * Returns a durable component scoped to one adapter at
	 * {@code :adapters/<name>} in the venue value. Trusted adapter code uses this for private,
	 * schema-owned operational state; user-managed storage continues to use
	 * caller-selected paths through ordinary operations.
	 */
	public AdapterState adapterState(String adapterName) {
		return venueState.adapterState(adapterName);
	}

	public AdapterState adapterState(String adapterName, AString owner) {
		return venueState.adapterState(adapterName, owner);
	}

	/**
	 * Builds a DID URL for an asset: {@code <venue-did>/a/<hex-hash>}
	 */
	public AString assetDIDURL(Hash hash) {
		return venueAssetPrefix.append(hash.toHexString());
	}

	public AString getDIDString() {
		return didString;
	}

	/**
	 * Fail-closed check that an operator-declared identity (config {@code did},
	 * covia#343) is one this venue can actually prove: a declared did:key must
	 * match the venue key pair — an explicit identity pin, so a venue started
	 * with the wrong seed or keystore refuses to run rather than silently
	 * assuming a new identity — and a declared did:web must match the public
	 * hostname's derived form. Shape validation lives in {@link Config}.
	 */
	private void validateDeclaredIdentity() {
		AString declared = config.getDID();
		if (declared == null) return;
		String d = declared.toString();
		if (d.startsWith("did:key:")) {
			AString derived = Strings.create("did:key:"
				+ Multikey.encodePublicKey(keyPair.getAccountKey()));
			if (!derived.equals(declared)) {
				throw new ConfigurationException("Declared venue identity " + declared
					+ " does not match the venue key pair (" + derived
					+ ") — wrong seed or keystore?");
			}
		} else if (d.startsWith("did:web:")) {
			AString web = webDID;
			if (!declared.equals(web)) {
				throw new ConfigurationException("Declared venue identity " + declared
					+ " does not match the venue's did:web form ("
					+ (web == null ? "no public hostname" : web) + ")");
			}
		}
	}

	private volatile Audit audit;

	/**
	 * This venue's security audit trail (covia#538). Records nothing unless the
	 * venue's config sets {@code logging.audit: true}; events are tagged with
	 * the venue's hostname, or its DID when it has none, so one process's
	 * stream can be attributed when it hosts several venues.
	 */
	public Audit audit() {
		Audit a = audit;
		if (a == null) {
			String name = config().getHostname();
			a = config().isAuditLogging()
				? new Audit(true, (name != null) ? name : String.valueOf(getDIDString()))
				: Audit.OFF;
			audit = a;
		}
		return a;
	}

	private volatile covia.venue.auth.VenueDIDVerifier didVerifier;

	/**
	 * The venue's DID signature verifier (covia#343): its own identity and local
	 * users from venue state, then remote identities through a method-keyed
	 * resolver registry. Built-ins support did:key and did:web; future methods
	 * can register without changing ingress, UCAN, or federation code.
	 */
	public covia.venue.auth.VenueDIDVerifier didVerifier() {
		covia.venue.auth.VenueDIDVerifier v = didVerifier;
		if (v == null) {
			synchronized (this) {
				if (didVerifier == null) {
					didVerifier = new covia.venue.auth.VenueDIDVerifier(this);
				}
				v = didVerifier;
			}
		}
		return v;
	}

	/**
	 * Attaches transport-presented UCAN grants to a request context: the single
	 * seam every transport (REST, MCP, A2A, SSE) uses. Each token is verified
	 * with the venue's DID verifier and judged by the venue's clock.
	 * Capability-bearing tokens are attached only for capability checks
	 * (UCAN.md §5.2). Proofs are additive grants: their presence never
	 * authenticates a caller, selects an execution namespace or instructs an
	 * operation. Empty-att target credentials remain only in the raw relay
	 * envelope. With no token presented, nothing is attached.
	 *
	 * @param rctx context for the authenticated caller (caller DID already set)
	 * @param ucans transport {@code ucans} vector, or null
	 * @return rctx with the presented proofs attached
	 */
	public RequestContext withTransportGrants(RequestContext rctx, AVector<ACell> ucans) {
		AVector<ACell> parsed = UcanJwtValidator.parseTransportUCANs(ucans,
			currentTimestamp().longValue() / 1000, didVerifier());
		if (parsed == null) return rctx;

		AVector<ACell> grants = Vectors.empty();
		for (long i = 0; i < parsed.count(); i++) {
			AMap<AString, ACell> map = RT.castMap(parsed.get(i));
			UCAN token = (map != null) ? UCAN.parse(map) : null;
			AVector<ACell> capabilities = (token != null) ? token.getCapabilities() : null;
			if (capabilities != null && !capabilities.isEmpty()) {
				grants = grants.conj(parsed.get(i));
			}
		}
		if (!grants.isEmpty()) rctx = rctx.withProofs(grants);
		// Retain the raw transport envelope for cross-venue forwarding (C3a):
		// proofs are self-verifying, but only the original signed JWTs verify at
		// the next hop, not the parsed maps. A target credential may be carried
		// here, but it remains inert and never enters the proof channel.
		if (ucans != null && !ucans.isEmpty()) rctx = rctx.withRawUcans(ucans);
		// Presented proofs are additive and never subtractive. To act with reduced
		// authority, hand the callee a narrower Authority (Authority.of(did, grants))
		// or present only the UCANs the request needs.
		return rctx;
	}

	/**
	 * Converts a venue-managed username to its canonical user DID. Publicly
	 * named venues use their did:web alias (for example
	 * {@code did:web:venue.example.com:u:alice}). A public hostname is required
	 * because a did:key identifies one key and is not a namespace for managed
	 * usernames.
	 */
	public AString managedUserDID(AString username) {
		if (username == null || username.isEmpty()) {
			throw new InvalidInputException("username is required");
		}
		if (!username.toString().matches(USERNAME)) {
			throw new InvalidInputException(
				"username may contain only letters, numbers, '.', '_' and '-'");
		}
		AString base = webDID;
		if (base == null) {
			throw new ConfigurationException("Venue-managed usernames require a public hostname "
				+ "so they can use did:web; pass a full user DID instead");
		}
		return Strings.create(base + ":u:" + username);
	}

	/** A venue-managed username, the {@code <name>} of {@code <webDID>:u:<name>}. */
	private static final String USERNAME = "[A-Za-z0-9._-]+";

	/** A principal in short form: a managed user, {@code u:<name>}, or that user's agent, {@code u:<name>:g:<agentId>}. */
	private static final java.util.regex.Pattern SHORT_FORM = java.util.regex.Pattern.compile(
		"u:" + USERNAME + "(" + java.util.regex.Pattern.quote(covia.grid.Principals.AGENT_SEP) + "[^:/]+)?");

	/** Refusal of a principal in short form on a venue with no public hostname, which names no users under it; the value follows. */
	public static final String NO_SHORT_FORM = "This venue has no public hostname, so no user is named u:<user> "
		+ "here; give the full DID instead of: ";

	/** Refusal of a value that starts as a principal in short form but is not one; the value follows. */
	public static final String NOT_A_SHORT_FORM = "A principal in short form is u:<user> or u:<user>:g:<agentId>, not: ";

	/**
	 * A principal as given, with a short form expanded: {@code u:bob} is
	 * {@code <webDID>:u:bob}, the DID {@link #managedUserDID} gives user
	 * {@code bob}, and {@code u:bob:g:helper} is his agent's DID. Anything else,
	 * a full DID or a keyword such as {@code "venue"}, is returned as it is.
	 * Expansion only names: it checks neither existence nor access. It is
	 * applied once, where a principal arrives as input; records hold the full
	 * DID (AUTHORITY.md, "Where names resolve").
	 *
	 * @throws InvalidInputException with {@link #NOT_A_SHORT_FORM} for a value
	 *         that starts {@code u:} but is no short form, or with
	 *         {@link #NO_SHORT_FORM} on a venue with no public hostname
	 */
	public AString expandPrincipal(AString principal) {
		if (principal == null || !CapabilityChecker.isShortForm(principal.toString())) return principal;
		if (!SHORT_FORM.matcher(principal.toString()).matches()) {
			throw new InvalidInputException(NOT_A_SHORT_FORM + principal);
		}
		AString base = webDID;
		if (base == null) throw new InvalidInputException(NO_SHORT_FORM + principal);
		return Strings.create(base + ":" + principal);
	}

	/** Refusal of a principal the venue's configuration names that is no principal here; the setting and the reason follow. */
	public static final String CONFIGURED_PRINCIPAL = "%s names no principal of this venue: %s";

	/**
	 * A principal the venue's configuration names at {@code setting}, with a
	 * short form expanded ({@link #expandPrincipal}), as a binding's or a
	 * project's {@code user} is when it is used.
	 *
	 * @throws ConfigurationException with {@link #CONFIGURED_PRINCIPAL} for a
	 *         value that starts as a short form and names no principal here
	 */
	public AString configuredPrincipal(String setting, AString principal) {
		try {
			return expandPrincipal(principal);
		} catch (InvalidInputException e) {
			throw new ConfigurationException(CONFIGURED_PRINCIPAL.formatted(setting, e.getMessage()), e);
		}
	}

	/**
	 * A path or resource as given, with a leading principal in short form
	 * expanded ({@link #expandPrincipal}): {@code u:bob/w/notes} is
	 * {@code <webDID>:u:bob/w/notes}, and {@code u:bob} alone is his DID, as a
	 * capability's {@code with} may name it. Leading slashes change nothing, as
	 * on any path. Any other value is returned as it is.
	 *
	 * @throws InvalidInputException as {@link #expandPrincipal} does
	 */
	public AString expandPath(AString path) {
		if (path == null || !CapabilityChecker.isShortForm(path.toString())) return path;
		String value = CoviaPath.relative(path.toString());
		int slash = value.indexOf('/');
		AString principal = expandPrincipal(Strings.create((slash < 0) ? value : value.substring(0, slash)));
		return (slash < 0) ? principal : Strings.create(principal + value.substring(slash));
	}

	/**
	 * {@code principals} with each entry of a list expanded ({@link #expandPrincipal}),
	 * as an {@code accepts} list or a callers gate's {@code callers} takes them.
	 * Keywords and anything not a list are returned as they are, for the
	 * value's own check.
	 */
	public ACell expandPrincipals(ACell principals) {
		if (!(principals instanceof AVector<?> list)) return principals;
		@SuppressWarnings("unchecked")
		AVector<ACell> expanded = (AVector<ACell>) list;
		for (long i = 0; i < list.count(); i++) {
			if (!(list.get(i) instanceof AString entry)) continue;
			AString full = expandPrincipal(entry);
			if (full != entry) expanded = expanded.assoc(i, full);
		}
		return expanded;
	}

	/**
	 * {@code caps} with each capability's {@code with} expanded
	 * ({@link #expandPath}), as caps given to an agent, a token, a callable or
	 * an approval request are. Anything malformed is returned as it is, for
	 * the caps' own check.
	 */
	public AVector<ACell> expandCaps(AVector<ACell> caps) {
		if (caps == null) return null;
		AVector<ACell> expanded = caps;
		for (long i = 0; i < caps.count(); i++) {
			if (!(caps.get(i) instanceof AMap<?, ?> map)) continue;
			@SuppressWarnings("unchecked")
			AMap<AString, ACell> grant = (AMap<AString, ACell>) map;
			AString with = RT.ensureString(grant.get(Capability.WITH));
			AString full = expandPath(with);
			if (full != with) expanded = expanded.assoc(i, grant.assoc(Capability.WITH, full));
		}
		return expanded;
	}

	/**
	 * Whether a DID is a venue-managed user identity minted under this venue's
	 * current {@code did:web} namespace.
	 *
	 * <p>This is deliberately stricter than a textual prefix check: the suffix
	 * must be one username segment accepted by {@link #managedUserDID(AString)}.
	 * An arbitrary DID merely registered at this venue remains externally
	 * controlled and must never be mistaken for a custodial identity.</p>
	 */
	public boolean isManagedUserDID(AString did) {
		return managedUserName(did) != null;
	}

	/**
	 * Local username encoded by a venue-managed DID, or null when the DID is
	 * outside this venue's exact named-user namespace.
	 */
	public AString managedUserName(AString did) {
		AString base = webDID;
		if (base == null || did == null) return null;
		return userNameBelow(did, base);
	}

	/** One valid username segment immediately below an exact DID base. */
	private static AString userNameBelow(AString did, AString base) {
		if (base == null || did == null) return null;
		String prefix = base + ":u:";
		String value = did.toString();
		if (!value.startsWith(prefix)) return null;
		String username = value.substring(prefix.length());
		if (username.isEmpty() || !username.matches(USERNAME)) return null;
		return Strings.create(username);
	}

	/**
	 * Root-authority policy for resources enforced by this venue: who may sign
	 * the root of a grant over a resource (UCAN.md, "Roots"). There are two
	 * kinds of root and no others:
	 *
	 * <ul>
	 * <li><b>An identity</b>, for its own resources and those of every identity
	 * this venue accepts it as signing in as: a {@code did:key} and the
	 * identities nested below it ({@link VenueAuthenticator#signsInAs}).</li>
	 * <li><b>This venue</b>, for everything it hosts ({@link #isHosted}). Its
	 * grants count only here: no other venue accepts it as a root.</li>
	 * </ul>
	 *
	 * <p>Being a root confers nothing by itself: a root reaches another
	 * identity's resources only by presenting a grant it signed.</p>
	 */
	public RootAuthorityPolicy rootAuthorityPolicy() {
		AString venueDID = getDIDString();
		return RootAuthorityPolicy.SELF_SOVEREIGN.or((root, resource) -> {
			// The owner as written, as users are keyed and grants are matched:
			// a differently encoded DID names nothing hosted here.
			AString owner = ownerOf(resource);
			if (root == null || owner == null) return false;
			if (VenueAuthenticator.signsInAs(root, owner)) return true;
			return venueDID.equals(root) && isHosted(owner);
		});
	}

	/**
	 * Whether this venue hosts the owner of {@code resource} (a DID or a DID
	 * URL): it keeps a user record for it, or it is one of the venue's own
	 * namespaces ({@link #isLocalDIDResource}), or it is an agent of one of those.
	 */
	public boolean isHosted(AString resource) {
		AString owner = ownerOf(resource);
		if (owner == null) return false;
		if (isLocalDIDResource(owner)) return true;
		return covia.grid.Principals.isAgentDID(owner) && isLocalDIDResource(covia.grid.Principals.userOf(owner));
	}

	/**
	 * Whether {@code resource} is a DID URL whose owner this venue does not
	 * host ({@link #isHosted}): it names something held on another venue.
	 * A bare path is never remote.
	 */
	public boolean isRemote(AString resource) {
		return ownerOf(resource) != null && !isHosted(resource);
	}

	/** Evaluate presented proofs under this venue's complete root policy. */
	public boolean proofsCover(RequestContext ctx, AString resource, AString ability, long now) {
		return proofsCover(ctx, resource, ability, now, null);
	}

	/** As above for a use that sends a value to {@code destination}: a proof's
	 *  {@code nb.url} caveat must cover it. */
	public boolean proofsCover(RequestContext ctx, AString resource, AString ability, long now,
			AString destination) {
		if (ctx == null) return false;
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) return proofsCover(frame, ctx.inNamespace(resource), ability, now, destination);
		return ctx.delegatedProofsCover(rootAuthorityPolicy(), resource, ability, now, destination);
	}

	/**
	 * Structural/temporal proof check without application caveat evaluation.
	 * This is intentionally separate from {@link #proofsCover}: callers may use
	 * it for a future validity horizon or diagnostics, never to permit a runtime
	 * action.
	 */
	public boolean proofsStructurallyCover(RequestContext ctx, AString resource,
			AString ability, long now) {
		if (ctx == null) return false;
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) return proofsStructurallyCover(frame, ctx.inNamespace(resource), ability, now);
		return covia.lattice.CapabilityChecker.proofsStructurallyCover(
			ctx.getProofs(), ctx.getAuthorityDID(), rootAuthorityPolicy(),
			resource, ability, now);
	}

	/**
	 * Resolves the runtime account for an authenticated DID. Authentication
	 * proves control of an identity; it does not implicitly provision an
	 * account unless the venue explicitly enables users.autoCreate.
	 */
	public User admitUser(AString did) {
		if (did == null) throw new AuthException("Authentication required");
		requireNotSubPrincipal(did);
		Users users = venueState.users();
		User user = users.user(did);
		if (user != null) return user;
		if (config.isUserAutoCreate()) {
			users.create(did);
			return users.ensure(did);
		}
		throw new AuthException("User is not registered at this venue: " + did
			+ ". Ask a venue administrator to provision it with user:create; "
			+ "public test venues may enable users.autoCreate.");
	}

	public static final String PROTECTED_USER = "The venue and public principals cannot be deleted";
	public static final String USER_DELETION_PENDING = "User access revoked; cleanup is pending unavailable adapters";

	/**
	 * Operator account deletion, with no implicit self-service authority. It
	 * needs no lock: the deletion commits in one transaction, a repeated
	 * deletion reuses the account's tombstone, each adapter's entry is finished
	 * against that tombstone, and the hooks for what lies outside the lattice
	 * are idempotent. So deletions may overlap each other and adapter
	 * activation.
	 */
	public ACell deleteUser(RequestContext ctx, AString did) {
		requireVenueAuthority(ctx, "users", Abilities.ADMIN_USER_DELETE);
		requireNotSubPrincipal(did);
		if (isVenuePrincipal(did) || publicPrincipal.equals(did)) {
			throw new InvalidInputException(PROTECTED_USER);
		}
		return eraseUser(ctx, did);
	}

	private ACell eraseUser(RequestContext ctx, AString did) {
		java.util.Map<String, AAdapter> registered;
		synchronized (this) {
			registered = new java.util.LinkedHashMap<>(disabledAdapters);
			registered.putAll(adapters);
		}
		java.util.Map<String, java.util.function.Consumer<AdapterState>> cleanups = new java.util.LinkedHashMap<>();
		registered.forEach((name, adapter) -> cleanups.put(name, state -> adapter.deleteUserState(did, state)));
		VenueState.DeletedUser deleted = venueState.beginUserDeletion(did, ctx.getAuthorityDID(), cleanups);
		// Persist revocation and retry evidence before invoking external effects.
		flush();
		RuntimeException failure = null;
		try {
			finishCoreUserDeletion(did, ctx.getJob());
		} catch (RuntimeException e) { failure = e; }
		for (AAdapter adapter : registered.values()) {
			if (!venueState.pendingUserDeletions(adapter.getName()).containsKey(did)) continue;
			try {
				adapter.onUserDeleted(did, deleted.previousUser());
				venueState.finishUserDeletion(adapter.getName(), did, deleted.tombstone());
			} catch (RuntimeException e) {
				if (failure == null) failure = e; else failure.addSuppressed(e);
			}
		}
		// An adapter registered since the list above was taken has state, so
		// the deletion marked it too, but its own retry at registration ran
		// before that mark. Retry for it now. A registration holds the engine
		// monitor throughout, so this list includes every one begun before the mark.
		java.util.List<AAdapter> joined = new java.util.ArrayList<>();
		synchronized (this) {
			for (AAdapter adapter : adapters.values()) {
				if (registered.get(adapter.getName()) != adapter) joined.add(adapter);
			}
			for (AAdapter adapter : disabledAdapters.values()) {
				if (registered.get(adapter.getName()) != adapter) joined.add(adapter);
			}
		}
		for (AAdapter adapter : joined) {
			try {
				resumeAdapterUserDeletions(adapter);
			} catch (RuntimeException e) {
				if (failure == null) failure = e; else failure.addSuppressed(e);
			}
		}
		flush();
		if (failure != null) throw failure;
		if (venueState.users().isDeleting(did)) {
			throw new UnavailableException(USER_DELETION_PENDING);
		}
		log.info("user.delete did={} by={}", did, ctx.getAuthorityDID());
		return deleted.tombstone();
	}

	/**
	 * Removes, in one transaction, what every registered adapter, enabled or
	 * not, holds for the deleted agent {@code agentDID}
	 * ({@link AAdapter#deleteAgentState}): its own keyring, for one. Agent
	 * deletion calls it each time, so a later agent given the same id starts
	 * with nothing of its predecessor's.
	 */
	public void deleteAgentState(AString agentDID) {
		java.util.Map<String, AAdapter> registered;
		synchronized (this) {
			registered = new java.util.LinkedHashMap<>(disabledAdapters);
			registered.putAll(adapters);
		}
		venueState.execute(draft -> registered.forEach((name, adapter) ->
			adapter.deleteAgentState(agentDID, draft.adapterState(name))));
		registered.values().forEach(adapter -> adapter.onAgentDeleted(agentDID));
	}

	private void finishCoreUserDeletion(AString did, covia.grid.Job deletingJob) {
		ACell tombstone = venueState.pendingUserDeletions("_venue").get(did);
		if (tombstone == null) return;
		jobs().cancelUserJobs(did, deletingJob);
		gridScheduler().cancelUser(did);
		venueState.finishUserDeletion("_venue", did, tombstone);
	}

	private void resumeCoreUserDeletions() {
		AMap<AString, ACell> pending = venueState.pendingUserDeletions("_venue");
		for (AString did : pending.keySet()) finishCoreUserDeletion(did, null);
		if (!pending.isEmpty()) flushNow();
	}

	/**
	 * Finishes the deletions still waiting on {@code adapter}. A deletion in
	 * progress may finish the same entry first, so each step holds only while
	 * the entry is pending: the state is removed in a transaction that checks
	 * it, and so can't touch an account recreated since.
	 */
	private void resumeAdapterUserDeletions(AAdapter adapter) {
		String name = adapter.getName();
		AMap<AString, ACell> pending = venueState.pendingUserDeletions(name);
		for (var entry : pending.entrySet()) {
			AString did = entry.getKey();
			ACell tombstone = entry.getValue();
			venueState.execute(draft -> {
				if (java.util.Objects.equals(tombstone, draft.pendingUserDeletions(name).get(did))) {
					adapter.deleteUserState(did, draft.adapterState(name));
				}
			});
			flushNow();
			if (!venueState.pendingUserDeletions(name).containsKey(did)) continue;
			adapter.onUserDeleted(did, null);
			venueState.finishUserDeletion(name, did, tombstone);
		}
		if (!pending.isEmpty()) flushNow();
	}

	/**
	 * Rejects an agent-shaped DID where a <em>user</em> identity is required.
	 *
	 * <p>An agent DID is {@code <owner>:g:<agentId>}, and that name also
	 * addresses agent {@code agentId} of the owner its prefix names. Admitting
	 * such a DID as a user in its own right would make one name mean two
	 * principals. Agents are minted by the venue as sub-principals of an existing
	 * account, never registered as users. A credential may authenticate an
	 * agent-shaped subject on an identity-only route, but that does not admit a
	 * user or establish a local owner relationship. This admission guard keeps
	 * such subjects out of native user routes and records.</p>
	 *
	 * <p>Self-issued subjects may use any installed DID method, so this check is
	 * an intentional method-independent admission invariant rather than an
	 * assumption about how the subject's signing key is represented.</p>
	 */
	public void requireNotSubPrincipal(AString did) {
		if (covia.grid.Principals.isAgentDID(did)) {
			throw new AuthException("Not a user identity: " + did
				+ " names an agent sub-principal of " + covia.grid.Principals.userOf(did)
				+ ". Agents are created with agent:create under an existing account, "
				+ "not registered as users.");
		}
	}

	/**
	 * Builds the venue DID document served at {@code /.well-known/did.json}.
	 *
	 * <p>The document {@code id} must equal the DID a resolver asked for (DID
	 * Core), so when the venue has a public hostname configured the document is
	 * presented under {@code did:web:<hostname>}, with the did:key in
	 * {@code alsoKnownAs} — making strict did:web resolution work (covia#167).
	 * Consumers respect the presented identity as-is: {@code alsoKnownAs} is
	 * the DID spec's informational same-subject cross-reference, never a
	 * canonical identity to re-bind to (covia#343 — the did:key is key
	 * material, published as a verification method; the identity a persistent
	 * venue presents is its did:web). Without a public hostname the document
	 * is served under the did:key directly, unchanged.</p>
	 *
	 * @param endpoint Service endpoint URL for the CoviaGrid service entry
	 * @return DID document map
	 */
	public AMap<AString, ACell> getDIDDocument(String endpoint) {
		AString canonicalDID=getDIDString();

		// Presentation identity: the declared DID when it is did:web; otherwise
		// the discoverable did:web form when a public hostname exists, else the
		// key-derived DID. Consumers retain docID exactly as presented.
		boolean aliased=(webDID!=null) && !webDID.equals(canonicalDID);
		AString docID=aliased ? webDID : canonicalDID;

		AString key=Multikey.encodePublicKey(keyPair.getAccountKey());
		AString keyID=Strings.create(docID+"#"+key);
		AVector<AString> keyVector=Vectors.create(keyID);

		AMap<AString,ACell> ddo=Maps.of(
			"id", docID,
			"@context", CoviaAPI.MULTIKEY_DID_CONTEXT,
			"verificationMethod",Vectors.of(Maps.of(
						"id",keyID,
						"type","Multikey",
						"controller",docID,
						"publicKeyMultibase",key
					)),
			"authentication",keyVector,
			"assertionMethod",keyVector,
			"capabilityDelegation",keyVector,
			"capabilityInvocation",keyVector,
			"service",Vectors.of(
					Maps.of(
							"id",Strings.create(docID+CoviaAPI.SERVICE_FRAGMENT),
							"type",CoviaAPI.SERVICE_TYPE,
							"serviceEndpoint",endpoint
					))
		);

		// Informational same-subject cross-reference (non-authoritative, DID
		// Core): consumers keep the identity they resolved — no rebinding.
		if (aliased) {
			ddo=ddo.assoc(Strings.intern("alsoKnownAs"), Vectors.create(canonicalDID));
		}

		return ddo;
	}

	public AccountKey getAccountKey() {
		return keyPair.getAccountKey();
	}

	/**
	 * Get the key pair for this venue engine.
	 * Used for signing venue-issued JWTs and other cryptographic operations.
	 * @return The venue's AKeyPair
	 */
	public AKeyPair getKeyPair() {
		return keyPair;
	}

	/**
	 * Gets the venue state wrapper for direct access to lattice state.
	 * @return VenueState wrapping this venue's lattice cursor
	 */
	public VenueState getVenueState() {
		return venueState;
	}

	/**
	 * The venue's clock: the application's time, for every timestamp the venue
	 * and its adapters write and every check against one. It may give several
	 * writes the same time. Elapsed time (intervals, timeouts, rate limits)
	 * stays on the system timer.
	 */
	public CVMLong currentTimestamp() {
		return application.venueContext().currentTimestamp();
	}

	/**
	 * The agent {@code agentId} of {@code owner}, or null when that user or
	 * agent does not exist or the agent is deleted ({@link Agent#isTerminated}):
	 * an agent that can act. It only resolves: whether a caller may use the
	 * agent is checked where it is used. {@link Agents#agent} also finds a
	 * deleted agent.
	 *
	 * @param owner The owning user's DID, may be null
	 * @param agentId The agent's id, may be null
	 */
	public Agent getAgent(AString owner, AString agentId) {
		if (owner == null || agentId == null) return null;
		User user = venueState.users().user(owner);
		Agent agent = (user == null) ? null : user.agents().agent(agentId);
		return (agent == null || agent.isTerminated()) ? null : agent;
	}

	/**
	 * As {@link #getAgent(AString, AString)}, for the agent an agent DID
	 * ({@code <owner>:g:<agentId>}) names; null for a DID that names no agent.
	 */
	public Agent getAgent(AString agentDID) {
		AString agentId = covia.grid.Principals.agentIdOf(agentDID);
		return (agentId == null) ? null : getAgent(covia.grid.Principals.userOf(agentDID), agentId);
	}

	/**
	 * As {@link #getAgent(AString, AString)}, for the agent {@code ref} names
	 * as {@code ctx}'s caller writes it ({@link AgentAddress#parse}): a relative
	 * reference names an agent of the user {@code ctx} acts for.
	 *
	 * @throws InvalidInputException if {@code ref} names no agent
	 */
	public Agent getAgent(RequestContext ctx, AString ref) {
		AgentAddress agent = AgentAddress.parse(ctx.getUserDID(), expandPath(ref));
		return getAgent(agent.owner(), agent.agentId());
	}

	/** Gets the live root cursor for top-level lattice regions. */
	public AForkableCursor<Index<Keyword, ACell>> getRootCursor() {
		return lattice;
	}

	/**
	 * Connects an owner's DLFS drives to the hosted lattice, enabling incremental blob
	 * persistence when this engine has a store-backed application host.
	 *
	 * <p>Hosts without a store retain heap-backed behaviour.</p>
	 */
	public convex.dlfs.DLFSDrives getDLFSDrives(AKeyPair ownerKey) {
		// Authored over the shared region's cursor with this owner's key; the
		// region the host delivers to holds no signer.
		var region = convex.dlfs.DLFSRegion.connect(application.dlfs().cursor(),
			application.hostStore(), ownerKey::signData,
			application.venueContext()::currentTimestamp);
		return region.drives(ownerKey.getAccountKey());
	}

	/** Refusal of a user's transaction whose request context names no user. */
	public static final String TRANSACTION_NEEDS_USER = "A transaction acts for a user, and the request context names none";

	/** Refusal of a drive in a user's transaction at a venue that runs no DLFS adapter. */
	public static final String NO_DLFS = "This venue runs no DLFS adapter, so a transaction here reaches no drives";

	/**
	 * Changes a user's workspace at this venue and their DLFS drives in one
	 * transaction: everything the callback changes through its
	 * {@link UserTransaction} commits together, or none of it does. The
	 * transaction acts for the context's user, on their own workspace and drives.
	 *
	 * <p>Before the transaction starts, a user with no DLFS key is given one,
	 * since creating it writes the venue. The callback then runs once on the
	 * application's transaction for this venue ({@link CoviaApplication#transact}),
	 * while every other write to the application waits: keep it short, use only
	 * the transaction, do no external I/O and do not wait for other threads.</p>
	 *
	 * <p>A commit is in memory: the host's next sync saves it and {@link #flush()}
	 * makes it durable, so flush before acknowledging the change elsewhere.</p>
	 *
	 * @param <R> The callback's result type
	 * @param ctx The request, whose user the transaction acts for
	 * @param work The changes
	 * @return The callback's result, once committed
	 * @throws IOException from the callback, which applies nothing
	 * @throws AuthException if the context names no user ({@link #TRANSACTION_NEEDS_USER})
	 * @throws NotFoundException if the user is not registered at this venue ({@link VenueState#UNKNOWN_USER})
	 * @throws IllegalStateException if called inside a transaction's callback,
	 *         before writing anything ({@link CoviaApplication#NESTED_TRANSACTION})
	 */
	public <R> R transact(RequestContext ctx, UserTransaction.Work<R> work) throws IOException {
		java.util.Objects.requireNonNull(ctx, "ctx");
		java.util.Objects.requireNonNull(work, "work");
		application.requireOutsideTransaction();
		AString userDID = ctx.getUserDID();
		if (userDID == null) throw new AuthException(TRANSACTION_NEEDS_USER);
		if (getVenueState().users().user(userDID) == null) {
			throw new NotFoundException(VenueState.UNKNOWN_USER, userDID.toString());
		}
		DLFSAdapter dlfs = (getAdapter("dlfs") instanceof DLFSAdapter running) ? running : null;
		if (dlfs != null) dlfs.ensureUserKey(ctx);
		try {
			return application.transact(getAccountKey(), draft -> {
				UserDraft tx = new UserDraft(ctx, getAccountKey(), draft, dlfs);
				try {
					return work.apply(tx);
				} catch (IOException e) {
					throw new WorkFailure(e);
				} finally {
					tx.finish();
				}
			});
		} catch (WorkFailure e) {
			throw e.getCause();
		}
	}

	/** Carries a user transaction's IOException through the application's transaction. */
	private static final class WorkFailure extends RuntimeException {
		private static final long serialVersionUID = 1L;

		WorkFailure(IOException cause) {
			super(cause);
		}

		@Override
		public synchronized IOException getCause() {
			return (IOException) super.getCause();
		}
	}

	public AString getName() {
		return config.getName();
	}

	public AMap<AString, ACell> getStats() {
		// Every registered user, managed and external alike — the same population
		// as user:list, not just the venue-managed named accounts (#524).
		AMap<AString, ACell> usersMap = getVenueState().users().getAll();
		// Count operations only; other declarations include models, skills and templates.
		long opCount = 0;
		for (var adapter : adapters.values()) {
			opCount += adapter.getOperationPaths().size();
		}
		return Maps.of(
				 "assets",getAssets().size(),
				 "users",usersMap != null ? usersMap.count() : 0,
				 "ops",opCount,
				 "jobs",countJobs()
				);
	}

	/** Total persisted jobs across all users — the {@code stats.jobs} count (#229). */
	public long countJobs() {
		AMap<AString, ACell> userData = getVenueState().users().getAll();
		if (userData == null) return 0;
		long total = 0;
		for (var entry : userData.entrySet()) {
			User user = getVenueState().users().user((AString) entry.getKey());
			if (user != null) total += user.jobs().size();
		}
		return total;
	}

	/**
	 * Gets the JobManager for job lifecycle operations.
	 * @return JobManager instance
	 */
	public JobManager jobs() {
		return jobManager;
	}

	/**
	 * Gets the per-venue grid scheduler — fires deferred grid-operation
	 * invocations. See {@code venue/docs/GRID_SCHEDULER.md}.
	 * @return Scheduler instance
	 */
	public Scheduler gridScheduler() {
		return gridScheduler;
	}

	/**
	 * Starts what this venue has due by {@code now}: its part of
	 * {@link CoviaApplication#update()}. Until the venue has started, and from
	 * its close on, nothing starts and the future is complete at once. The
	 * future gives the Jobs started.
	 */
	CompletableFuture<List<Job>> update(long now) {
		return gridScheduler.update(now);
	}

	/**
	 * When this venue next needs an update ({@link Scheduler#nextUpdateTime}), or
	 * {@link Long#MAX_VALUE} for none.
	 */
	long nextUpdateTime() {
		return gridScheduler.nextUpdateTime();
	}

	/** The application this venue is mounted in. */
	public CoviaApplication application() {
		return application;
	}

	/**
	 * The live agent event tap (#394). In-process consumers subscribe here —
	 * per agent or venue-wide — and see the same ordered events the REST
	 * stream {@code GET /agents/{id}/sse} carries. See AGENT_LOOP.md §2.6.
	 * @return AgentEvents instance
	 */
	public AgentEvents agentEvents() {
		return agentEvents;
	}

	/**
	 * The guards on agents' tool calls: an in-process host registers one to
	 * pass or refuse each operation call before it runs. See AGENT_LOOP.md §2.6.
	 * @return ToolGuards instance
	 */
	public ToolGuards toolGuards() {
		return toolGuards;
	}

	/**
	 * Re-derives every agent's single {@code agent:trigger} wake event from the
	 * authoritative per-thread {@code wakeTime} fields in the lattice. Called
	 * once during {@link #start()}: the {@code :schedule} index already
	 * persists across restarts, but a crash could leave a stored handle stale,
	 * so each agent is rebuilt idempotently (cancel any prior handle, re-arm at
	 * the earliest pending wake). See {@code venue/docs/GRID_SCHEDULER.md §8}.
	 */
	void rebuildSchedulerFromLattice() {
		AMap<AString, ACell> userData = venueState.users().getAll();
		if (userData == null || userData.isEmpty()) return;

		int count = 0;
		for (var userEntry : userData.entrySet()) {
			AString userDid = (AString) userEntry.getKey();
			User user = venueState.users().user(userDid);
			if (user == null) continue;
			for (var agentEntry : user.agents().all().entrySet()) {
				AString agentId = (AString) agentEntry.getKey();
				if (!(agentEntry.getValue() instanceof AMap)) continue;
				Agent agent = user.agent(agentId);
				if (agent == null) continue;
				if (gridScheduler.rescheduleAgentWake(userDid, agentId)) count++;
			}
		}
		if (count > 0) {
			log.info("Scheduler: re-armed {} pending agent wake(s) from lattice", count);
		}
	}

	// ========== Cross-user authorisation ==========

	/**
	 * The single cross-user authorisation gate (covia#102): may this caller
	 * act on a resource belonging to another user?
	 *
	 * <p>Three rights compose, checked in order:</p>
	 * <ol>
	 *   <li><b>Ambient public access</b> (covia#254) — a resource owned by the
	 *       venue's PUBLIC identity follows the public capability grant scope for
	 *       ANY caller: an authenticated caller is at least as privileged as
	 *       the anonymous one. Checked only when the resource is actually
	 *       public-owned; tracks operator policy ({@code auth.public.caps} —
	 *       default read-only, widened at the operator's own risk).</li>
	 *   <li><b>Target-side admission</b> (covia#447) — an agent record's
	 *       {@code config.accepts}: the owner's standing policy for who may
	 *       talk to that agent ({@code agent/request}, {@code agent/message})
	 *       without a delegation — the venue operator, principals and what
	 *       acts for them, or anyone — used only where the caller's narrowing
	 *       covers it. Consulted for that one resource shape and those
	 *       abilities only. See {@link Admission}.</li>
	 *   <li><b>Presented UCAN proofs</b> — the pure fail-closed delegation
	 *       check ({@link covia.lattice.CapabilityChecker#proofsCover}).</li>
	 * </ol>
	 */
	public boolean crossUserAllows(RequestContext ctx, AString resource, AString ability) {
		return crossUserAllows(ctx, resource, ability, null);
	}

	/** As above for a use that sends a value to {@code destination}: a grant's
	 *  {@code nb.url} caveat, in the public scope or a presented proof, must cover it. */
	public boolean crossUserAllows(RequestContext ctx, AString resource, AString ability, AString destination) {
		if (ctx == null || resource == null || ability == null) return false;
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) return crossUserAllows(frame, ctx.inNamespace(resource), ability, destination);
		// The venue's explicitly addressed asset catalog is public. This is NOT
		// true of another user's /a/: knowing a hash is not authorisation to read
		// someone else's asset. On user-facing APIs a bare hash names the caller's
		// own /a/; internal operation resolution retains a documented compatibility
		// fallback for installed venue operations.
		if (isVenueCatalogRead(resource, ability)) return true;
		if (auth.isPublicAccessEnabled()) {
			if (resource.equals(publicPrincipal) || resource.startsWith(publicPathPrefix)) {
				AString publicDID = publicPrincipal;
				convex.core.data.AVector<ACell> publicScope = auth.getPublicScope(publicDID);
				// null scope = operator-configured unrestricted public access
				if (publicScope == null
						|| ctx.denialUnder(publicScope, resource, ability, publicDID, destination) == null) {
					return true;
				}
			}
		}
		if (admissionAllows(ctx, resource, ability)) return true;
		return proofsCover(ctx, resource, ability, currentTimestamp().longValue() / 1000, destination);
	}

	/** The abilities that mean "talk to this agent": submit a request or a message. */
	private static boolean isTalkAbility(AString ability) {
		return Abilities.AGENT_REQUEST.equals(ability) || Abilities.AGENT_MESSAGE.equals(ability);
	}

	/**
	 * Target-side admission (covia#447): the resource owner's own standing policy
	 * for who may talk to their agent, consulted for exactly one resource shape —
	 * an agent record {@code <owner>/g/<id>} — and the two talk abilities. A
	 * principal it names admits whatever acts for it ({@link #actsFor}), each
	 * only where its narrowing covers the act ({@link #admissionCovers}). The
	 * policy algebra is {@link Admission}; this method locates the record and
	 * the caller's chain.
	 */
	private boolean admissionAllows(RequestContext ctx, AString resource, AString ability) {
		return isTalkAbility(ability) && acceptsAdmit(ctx, resource) && narrowingAllows(ctx, resource, ability);
	}

	/**
	 * Whether the admission policy of the agent at {@code resource} admits what
	 * {@code ctx}'s caller acts for, before what narrows the caller is
	 * considered. False when {@code resource} is not an agent record here.
	 */
	private boolean acceptsAdmit(RequestContext ctx, AString resource) {
		if (ctx == null || ctx.getAuthorityDID() == null) return false;
		Accepts accepts = acceptsAt(resource);
		return accepts != null && sessionCaller(ctx).admittedBy(accepts.policy());
	}

	/** The admission policy in force somewhere: an agent's {@code accepts}, or a session's own; null for none stated. */
	private record Accepts(ACell policy) {}

	/**
	 * The admission policy for talking at {@code resource}, an agent record
	 * {@code <owner>/g/<id>} or one of its sessions, whose own
	 * {@code accepts}, when it has one, stands for the agent's. Null when
	 * {@code resource} is neither here. Admission ({@link #acceptsAdmit}) and
	 * the rule an {@code "owner"} policy is ({@link #admissionRule}) both read
	 * it, so they never disagree on which policy governs a resource.
	 */
	private Accepts acceptsAt(AString resource) {
		if (resource == null) return null;
		AString owner = ownerOf(resource);
		if (owner == null) return null;
		String rest = resource.toString().substring(owner.toString().length());
		if (!rest.startsWith("/g/")) return null;
		String agentId = rest.substring(3);
		String sessionHex = null;
		int slash = agentId.indexOf('/');
		if (slash >= 0) {
			// <owner>/g/<id>/sessions/<sid>: talking within one session, whose
			// own accepts, when it has one, stands for the agent's.
			String tail = agentId.substring(slash);
			agentId = agentId.substring(0, slash);
			if (!tail.startsWith(SESSIONS_SEGMENT)) return null;
			sessionHex = tail.substring(SESSIONS_SEGMENT.length());
			if (sessionHex.isEmpty() || sessionHex.indexOf('/') >= 0) return null;
		}
		if (agentId.isEmpty()) return null;
		User user = venueState.users().user(owner);
		Agent agent = (user != null) ? user.agent(agentId) : null;
		if (agent == null) return null;
		AMap<AString, ACell> own = null;
		if (sessionHex != null) {
			Blob sid = covia.grid.HexId.parse(Strings.create(sessionHex));
			own = (sid != null) ? Session.config(agent.sessions().get(sid)) : null;
		}
		return new Accepts(Admission.policy(agent.getConfig(), own));
	}

	/**
	 * The rule an {@code accepts} of {@link Admission#OWNER} is on talking at
	 * {@code named} (RULES.md, "An agent's accepts"): the owner gate, with
	 * nothing listed, on that agent or session for {@code ability}. Null
	 * for any other policy, resource or ability. The policy is the owner's
	 * own statement in the agent's config, so the rules check
	 * ({@link #ruleDenial}) asks it beside the rules the owner has stored,
	 * and it binds whoever they bind: the owner's agents and whoever holds a
	 * grant included.
	 */
	private ACell admissionRule(AString named, AString ability) {
		if (!isTalkAbility(ability)) return null;
		Accepts accepts = acceptsAt(named);
		if (accepts == null || !Admission.OWNER.equals(accepts.policy())) return null;
		return Capability.create(named, ability).assoc(Capability.NB, Maps.of(Cap.GATE, RuleAdapter.OWNER_GATE));
	}

	/** The path segment under an agent record that names one of its sessions. */
	private static final String SESSIONS_SEGMENT = "/sessions/";

	/**
	 * The resource for talking to agent {@code agentAddress} within session
	 * {@code sid}: {@code <owner>/g/<id>/sessions/<sid>}. A grant or caps over
	 * the agent cover it, and admission there follows the session's own
	 * {@code accepts} when it has one ({@link #acceptsAdmit}).
	 */
	public static AString sessionResource(AString agentAddress, Blob sid) {
		return Strings.create(agentAddress + SESSIONS_SEGMENT + sid.toHexString());
	}

	/**
	 * The caller of {@code ctx} as admission sees it: whom it acts for
	 * ({@link #actsFor}) and whether an {@code accepts} policy admits it
	 * ({@link Admission#admits}), before what narrows it is considered.
	 */
	public Agent.SessionCaller sessionCaller(RequestContext ctx) {
		AString caller = ctx.getAuthorityDID();
		AString account = ctx.getUserDID();
		return new Agent.SessionCaller() {
			@Override public boolean actsFor(AString named) {
				return caller != null && Engine.this.actsFor(account, caller, named);
			}
			@Override public boolean admittedBy(ACell accepts) {
				if (caller == null) return false;
				AString web = webDID;
				boolean actsForVenue = actsFor(getDIDString()) || (web != null && actsFor(web));
				return Admission.admits(accepts, this::actsFor, actsForVenue, isPublicPrincipal(caller));
			}
		};
	}

	/**
	 * Whether what narrows the authority {@code ctx} acts with covers
	 * {@code (resource, ability)}, so that it may use what an admission gives
	 * it there: an {@code accepts} or a gate (AUTHORITY.md, Admission). Being
	 * admitted is part of the named principal's authority, which a request holds
	 * only as narrowed: by the caps of every agent on its chain of controllers,
	 * and by its access tokens and callable. The venue's public principal has no
	 * caps; its public scope is its whole authority, not a narrowing.
	 */
	public boolean admissionCovers(RequestContext ctx, AString resource, AString ability) {
		if (ctx == null) return false;
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) return admissionCovers(frame, ctx.inNamespace(resource), ability);
		return narrowingAllows(ctx, resource, ability);
	}

	/** As {@link #admissionCovers}, on a context acting with its own authority. */
	private boolean narrowingAllows(RequestContext ctx, AString resource, AString ability) {
		if (!narrowingsCover(ctx, resource, ability, null)) return false;
		if (isPublicPrincipal(ctx.getAuthorityDID())) return true;
		AVector<ACell> scope = ctx.scopeFor(resource);
		return scope == null || ctx.denialUnder(scope, resource, ability, ctx.getUserDID(), null) == null;
	}

	/**
	 * Whether {@code principal} acts with {@code named}'s authority: it is that
	 * principal, or an agent whose controller does, up its chain of controllers
	 * as their records name them (AUTHORITY.md, Admission). An agent-shaped DID
	 * counts only as the agent a record of that exact form names, and a chain
	 * that loops or meets an agent with no record acts for no one beyond it.
	 */
	public boolean actsFor(AString principal, AString named) {
		if (principal == null || named == null) return false;
		return actsFor(accountOf(principal), principal, named);
	}

	/** As {@link #actsFor(AString, AString)}, for {@code principal} in {@code owner}'s account as a context or record names it. */
	private boolean actsFor(AString owner, AString principal, AString named) {
		Set<AString> seen = new HashSet<>();
		while (principal != null) {
			if (principal.equals(named)) return true;
			AString agentId = agentIdIn(owner, principal);
			if (agentId == null || !seen.add(principal)) return false;
			Agent agent = getAgent(owner, agentId);
			if (agent == null) return false;
			principal = agent.getController();
			owner = accountOf(principal);
		}
		return false;
	}

	/** The account a principal a record names belongs to: its owner's for an agent, its own otherwise. */
	private static AString accountOf(AString principal) {
		return covia.grid.Principals.isAgentDID(principal) ? covia.grid.Principals.userOf(principal) : principal;
	}

	/**
	 * Whether {@code principal} is the venue operator's own user identity — the
	 * venue's canonical DID or its {@code did:web} alias. Agents the venue owns
	 * have this as their user, so "the venue" as an admission class means the
	 * operator and the operator's agents, never every user hosted here.
	 */
	public boolean isVenuePrincipal(AString principal) {
		if (principal == null) return false;
		if (principal.equals(getDIDString())) return true;
		AString web = webDID;
		return web != null && principal.equals(web);
	}

	/** Refusals of acting as another user. */
	public static final String SUDO_AUTH_REQUIRED = "Authentication required for " + Abilities.ADMIN_SUDO;
	public static final String SUDO_DENIED = "Sudo denied: requires " + Abilities.ADMIN_SUDO + " on %s from that user";
	/** Why a request an access token or a callable narrows may not act for another user. */
	public static final String SUDO_NARROWED = "A request through an access token or a callable cannot act for another user (admin/sudo)";
	/** Why nobody acts as the venue or its public principal through {@code admin/sudo}; the target follows. */
	public static final String SUDO_NOT_A_USER = "Nobody acts as the venue or its public principal through admin/sudo: %s";

	/**
	 * A call from {@code ctx} into {@code userDID} under {@code admin/sudo}, as
	 * {@code sudo} on Unix is: the user's whole authority, as the user's own
	 * request would hold it ({@link #context(AString)}), with the delegate's
	 * authority as the frame's caller ({@link RequestContext#calledFrom}). The
	 * grants the delegate presents do not bound it, so what it does and makes is
	 * the user's. Entry is checked once, here: the request names a principal, no
	 * access token or callable narrows it, and it holds {@code admin/sudo} on the
	 * user, whatever request it is (deferred work and an agent's tool call
	 * included). The venue's own DID and its public principal are no user to
	 * enter. The call keeps the delegate's job, cancellation and origin,
	 * so acts that need the user in person refuse it ({@link #inPersonDenial}),
	 * and its route gains the user adapter's record vouching for the user.
	 * A request already in the user's account is returned as it is.
	 */
	public RequestContext sudoContext(RequestContext ctx, AString userDID) {
		AString delegate = (ctx == null) ? null : ctx.getAuthorityDID();
		if (delegate == null || isPublicPrincipal(delegate)) throw new AuthException(SUDO_AUTH_REQUIRED);
		if (userDID == null) throw new InvalidInputException("Target user DID is required");
		requireNotSubPrincipal(userDID);
		if (userDID.equals(ctx.getUserDID())) return ctx;
		if (isVenuePrincipal(userDID) || isPublicPrincipal(userDID)) {
			throw new AuthException(SUDO_NOT_A_USER.formatted(userDID));
		}
		// Acting as another user takes that user's whole authority, which no
		// token's or callable's caps bound, so a request either narrows never enters
		if (ctx.isNarrowed()) throw new AuthException(SUDO_NARROWED);
		if (!crossUserAllows(ctx, userDID, Abilities.ADMIN_SUDO)) {
			throw new AuthException(SUDO_DENIED.formatted(userDID));
		}
		// The request is handed to the user, which its route records, so whoever
		// it reaches sees who acted as the user
		return context(userDID).calledFrom(ctx).via(SUDO_ADAPTER, Maps.of(Fields.OPERATION, SUDO_OPERATION),
			covia.venue.RouteText.of(Abilities.ADMIN_SUDO.toString()));
	}

	private static final AString SUDO_ADAPTER = Strings.intern(covia.adapter.UserAdapter.NAME);
	/** The user adapter's operation that hands a request to a user ({@code user:sudo}). */
	private static final AString SUDO_OPERATION = Strings.intern("sudo");

	/** A read of the venue's explicitly addressed content catalog
	 *  ({@code <venueDID>/a/…}). It is public only for reads and only for the
	 *  venue's own DID; bare hashes and another user's {@code /a/} are private.
	 *  The venue's view {@code v/} is every request's own, read of right, so
	 *  {@code <venueDID>/v/…} names no place. */
	private boolean isVenueCatalogRead(AString resource, AString ability) {
		if (!Capability.CRUD_READ.equals(ability) && !Abilities.ASSET_READ.equals(ability)) return false;
		return resource.startsWith(venueAssetPrefix)
			|| (webAssetPrefix != null && resource.startsWith(webAssetPrefix));
	}

	/**
	 * The single gate for LOCAL, per-DID resource access ({@code a/}, {@code w/},
	 * {@code s/}, {@code g/}, {@code j/}, …), governed uniformly for reads and
	 * mutations alike — an asset ({@code a/}) exactly like a workspace path
	 * ({@code w/}). The caller's own resource goes through the capability scope
	 * seam; another user's needs {@code ability} rights it holds (a presented
	 * proof, admission, or public / venue-catalog policy), as
	 * {@link #authorityCovers} rules for any identity this venue hosts. A local
	 * path under a DID this venue does not host is refused the same way. A
	 * cross-user resource the caller has no rights to is a <b>denial</b>, never
	 * a silent miss.
	 *
	 * <p>Returns the DID whose namespace the operation targets — the named owner
	 * of an explicit {@code did:…/} resource (the caller's own, an agent's own
	 * DID, or another principal's it is authorised for), the request's namespace
	 * for a bare one — so a read serves, and a write lands in, exactly the right store.
	 * Callers that locate the target separately (e.g. via {@code resolveDIDURL})
	 * may ignore the return.</p>
	 *
	 * <p>This is the LOCAL access gate. It is not the invoke path (invoking an
	 * operation is a choice of what to run, {@link #requireInvoke}, not access
	 * to its owner's namespace) and it is not for remote references (another
	 * venue's DID), which federation resolves by asking that venue.</p>
	 */
	public AString requireLocalAccess(RequestContext ctx, AString resource, AString ability) {
		return requireLocalAccess(ctx, resource, ability, null);
	}

	/** As above for a use that sends the resource's value to {@code destination}
	 *  (a secret into an outbound request): a grant's {@code nb.url} caveat must
	 *  cover it. */
	public AString requireLocalAccess(RequestContext ctx, AString resource, AString ability, AString destination) {
		AString owner = grantedLocalAccess(ctx, resource, ability, destination);
		requireRules(ctx, resource, ability, destination);
		return owner;
	}

	/** {@link #requireLocalAccess} before the rules on the resource are asked. */
	private AString grantedLocalAccess(RequestContext ctx, AString resource, AString ability, AString destination) {
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) {
			requireStanding(ctx);
			return grantedLocalAccess(frame, ctx.inNamespace(resource), ability, destination);
		}
		if (ownedByCaller(ctx, resource) || (ctx != null && controlsAgentAt(ctx, resource))) {
			requireGrants(ctx, resource, ability, destination);      // own namespace → scope seam
			AString owner = ownerOf(resource);
			return (owner != null) ? owner : (ctx != null) ? ctx.getUserDID() : null;
		}
		// Any other DID, hosted here or not: a local path under a DID this venue
		// does not host names nothing here, and is refused as any other's is.
		if (!crossUserAllows(ctx, resource, ability, destination)) {
			throw anothersDenial(ctx, resource, ability);
		}
		return ownerOf(resource);                               // authorised cross-user → the owner's store
	}

	/**
	 * Point-of-action gate for a resource that may be the caller's own, another
	 * principal's on this venue, or a remote or scheme reference. A resource
	 * this venue hosts goes through {@link #requireLocalAccess}; a remote or
	 * scheme reference through the capability seam, which reaches no hosted
	 * identity's resource by scope alone ({@link #authorityCovers}).
	 */
	public void requireResourceAccess(RequestContext ctx, AString resource, AString ability) {
		requireResourceAccess(ctx, resource, ability, null);
	}

	/** As above for a use that sends the resource's value to {@code destination}. */
	public void requireResourceAccess(RequestContext ctx, AString resource, AString ability, AString destination) {
		if (isHosted(resource)) {
			requireLocalAccess(ctx, resource, ability, destination);
		} else {
			requireAuthority(ctx, resource, ability, destination);
		}
	}

	/** Why a principal may not grant what it is root of: its scope leaves out the right to grant it. */
	public static final String GRANT_BEYOND_SCOPE = "Your scope does not include the right to grant";

	/** Why a principal may not grant what it is not root of: it presents no right to grant it. */
	public static final String NO_GRANTING_RIGHT = "Not yours to grant, and your presented grants hold no right to grant";

	/** Why a principal may not grant beyond the granting right it grants under. */
	public static final String GRANT_OUTLIVES_RIGHT = "What you grant must not outlive the granting right it is "
		+ "granted under: grant it for a shorter time, or present a right that lasts";

	/**
	 * May {@code ctx} grant {@code can} on {@code resource}? The check on every
	 * grant the venue signs ({@code ucan:issue}): you pass on only what you
	 * could grant.
	 *
	 * <ul>
	 * <li>A principal is root of its own resources, of an identity's it signs in
	 * as, and of its agents' (UCAN.md, "Roots"), and so is anything acting with
	 * its authority: an agent with its owner's, a request under {@code admin/sudo}
	 * with the target's. That is the authority it has of its own, never what
	 * others have granted it. Its scope must include {@code grant/<can>} there,
	 * as having no scope does.</li>
	 * <li>Over anything else, its presented grants must hold {@code grant/<can>},
	 * through {@code exp} as well as now.</li>
	 * </ul>
	 *
	 * <p>Nobody here is root of what the venue does not host, such as another
	 * venue's resources or a file: a capability over it only bounds what its
	 * holder may ask for, so it is granted as part of {@code namespace}.</p>
	 *
	 * @param namespace the namespace bare and match-any resources are in
	 * @param resource an absolute resource, or null for every resource in {@code namespace}
	 * @param exp when what is granted expires, or null for never
	 * @param destination the {@code nb.url} its use is checked against, if any
	 * @throws AuthException saying why not
	 */
	public void requireGrantable(RequestContext ctx, AString namespace, AString resource, AString can,
			Long exp, AString destination) {
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) {
			requireGrantable(frame, namespace, ctx.inNamespace(resource), can, exp, destination);
			return;
		}
		AString grant = Strings.create("grant/" + can);
		AString owner = isHosted(resource) ? ownerOf(resource) : namespace;
		// Presented grants are checked against the whole namespace for a match-any resource.
		AString target = (resource != null) ? resource : namespace;
		boolean root = isRootOf(ctx.getAuthorityDID(), owner) || isRootOf(ctx.getUserDID(), owner);
		if (root) {
			AVector<ACell> scope = ctx.getCaps();
			if (scope == null || ctx.denialUnder(scope, resource, grant, ctx.getUserDID(), destination) == null) return;
		}
		// A presented granting right adds authority only within the token or
		// callable through which this request acts, as for any other action.
		if (!narrowingsCover(ctx, target, grant, destination)) {
			throw new AuthException(GRANT_BEYOND_SCOPE + " " + can + " on " + target);
		}
		if (!proofsCover(ctx, target, grant, currentTimestamp().longValue() / 1000, destination)) {
			throw new AuthException((root ? GRANT_BEYOND_SCOPE : NO_GRANTING_RIGHT) + " " + can + " on " + target);
		}
		// Granted under presented rights: they must still hold at the horizon,
		// unbounded for what never expires. Dynamic gates rule on the grant
		// happening now (above); they do not run again against a future use.
		long horizon = (exp == null) ? Long.MAX_VALUE : exp - 1;
		if (!proofsStructurallyCover(ctx, target, grant, horizon)) {
			throw new AuthException(GRANT_OUTLIVES_RIGHT + " (" + grant + " on " + target + ")");
		}
	}

	/** Whether {@code principal} is root of {@code owner}: it, an identity it signs in as, or one of its agents. */
	private static boolean isRootOf(AString principal, AString owner) {
		if (principal == null || owner == null) return false;
		return principal.equals(owner) || VenueAuthenticator.signsInAs(principal, owner)
			|| (covia.grid.Principals.isAgentDID(owner) && principal.equals(covia.grid.Principals.userOf(owner)));
	}

	/**
	 * Point-of-action gate for reading an <b>asset's metadata</b>: either
	 * {@code crud/read} or {@code asset/read} over that resource is enough.
	 *
	 * <p>Metadata is one thing whichever way it is addressed, so which ability
	 * happens to fit the ref's <i>shape</i> must not decide whether a holder
	 * can read it. Without this, the same skill is readable or not depending on
	 * whether it was reached by path or by hash — and, worse, on whether its
	 * author wrote a {@code name} field, since that decides whether resolution
	 * needs the content too.</p>
	 *
	 * <p><b>The alternative is only ever accepted in the narrowing
	 * direction.</b> For a content-addressed ref, {@code crud/read} over that
	 * same hash also suffices — a caller holding it was granted something
	 * strictly narrower than the public {@code asset/read}. The reverse is NOT
	 * true: the public read-only scope grants {@code asset/read} <i>unscoped</i>
	 * ({@code with: ""}), because content addressing means you must already
	 * hold the hash to ask for it. Honouring that grant against a PATH would
	 * turn it into a licence to read every user's workspace metadata, so a path
	 * still requires {@code crud/read} over that path and nothing else.</p>
	 *
	 * <p>A path is read as data, where it lives ({@link #requirePathRead}). A
	 * bare hash names no place: it is the caller's own asset when the caller's
	 * store holds it, and otherwise one in the venue's catalog, which every
	 * principal reads.</p>
	 *
	 * <p>Content bytes are not covered here — {@link #resolveContent} keeps its
	 * own {@code asset/read} pin.</p>
	 *
	 * @param resource the asset ref or path whose metadata is being read
	 * @throws covia.exception.AuthException when no accepted ability is held
	 */
	public void requireMetadataRead(RequestContext ctx, AString resource) {
		if (resource == null) return;
		Hash bare = HexId.parseHash(resource);
		if (bare != null) {
			AString user = (ctx == null) ? null : ctx.getUserDID();
			if (getAssetRecord(bare, user) == null) return;   // the venue's catalog, or nothing
		} else if (AssetAdapter.parseAssetId(resource) == null) {
			requirePathRead(ctx, resource);
			return;
		}
		assetRead(can -> {
			requireResourceAccess(ctx, resource, can);
			return null;
		});
	}

	/**
	 * As {@link #requireMetadataRead}, for an asset's metadata by a
	 * content-addressed reference to a store this venue holds:
	 * {@code asset/read}, or {@code crud/read} over that hash, through
	 * {@link #requireLocalAccess}.
	 *
	 * @return the owner whose store it is read from ({@link #requireLocalAccess})
	 * @throws covia.exception.AuthException naming {@code asset/read} when neither is held
	 */
	public AString requireLocalAssetRead(RequestContext ctx, AString ref) {
		return assetRead(can -> requireLocalAccess(ctx, ref, can));
	}

	/**
	 * {@code check} with {@code asset/read}, else with {@code crud/read}: a
	 * grant of either ability over a hash is enough to read the asset's
	 * metadata. Reports the lack of the expected ability.
	 *
	 * <p>The second ability stands in for a missing grant only: a rule's
	 * refusal is final, and each check asks the rules on both abilities
	 * ({@link #ruleAbilities}).</p>
	 */
	private static <T> T assetRead(java.util.function.Function<AString, T> check) {
		try {
			return check.apply(Abilities.ASSET_READ);
		} catch (RuleRefusedException refused) {
			throw refused;
		} catch (covia.exception.AuthException denied) {
			try {
				return check.apply(Capability.CRUD_READ);
			} catch (RuleRefusedException refused) {
				throw refused;
			} catch (covia.exception.AuthException alsoDenied) {
				throw denied;
			}
		}
	}

	/**
	 * Whether an absolute DID resource is hosted by this venue.
	 *
	 * <p>An existing user record is authoritative. The venue's canonical DID,
	 * public principal, did:web alias, and managed users are also local before
	 * their first write creates a user record. Callers that route mutable paths
	 * use this distinction to avoid creating a shadow local user for a genuinely
	 * remote did:web target.</p>
	 */
	public boolean isLocalDIDResource(AString resource) {
		AString owner = ownerOf(resource);
		if (owner == null) return false;
		if (venueState.users().user(owner) != null) return true;

		if (owner.equals(didString) || owner.equals(publicPrincipal)) return true;
		if (webDID == null) return false;
		return owner.equals(webDID)
			|| owner.equals(webPublicPrincipal)
			|| owner.startsWith(webManagedUserPrefix);
	}

	/**
	 * Whether a principal is this venue's synthetic public user.
	 *
	 * <p>The public user is a shared authorization namespace, not an
	 * authenticated identity. Stateful facilities must not use it as an owner,
	 * even if an operator grants public invocation of their operations.</p>
	 */
	public boolean isPublicPrincipal(AString principal) {
		if (principal == null) return false;
		return principal.equals(publicPrincipal) || principal.equals(webPublicPrincipal);
	}

	/** The venue's public (anonymous) principal, {@code <venue>:public}. */
	public AString publicPrincipal() {
		return publicPrincipal;
	}

	/**
	 * The context {@code principal} acts under now, in its own namespace. This
	 * and {@link #context(AString, AString)} are where the venue decides, from
	 * its own state, what a principal may do; {@link RequestContext#of} only
	 * builds a context already decided or recorded.
	 *
	 * <ul>
	 *   <li>The public principal, as every door presents it
	 *       ({@code <venue>:public}), holds the operator's public scope
	 *       ({@code auth.public.caps}).</li>
	 *   <li>An agent-shaped DID holds nothing: its name establishes no
	 *       relationship with the owner it names, so its authority comes only
	 *       from proofs it presents.</li>
	 *   <li>An adapter's principal, or one of its sub-principals
	 *       ({@link covia.adapter.AAdapter#principal()}), holds nothing: it
	 *       says who a message is from.</li>
	 *   <li>Any other principal, the venue included, is unrestricted in its own
	 *       namespace.</li>
	 * </ul>
	 *
	 * <p>It has no origin: the venue making a context for a principal, for a
	 * bot's listed senders or for work it carries on, does not make that
	 * principal present. A request that authenticated is
	 * {@link #requestContext}.</p>
	 *
	 * @param principal the acting DID, or null for anonymous
	 * @throws AuthException for the public principal while public access is off
	 */
	public RequestContext context(AString principal) {
		if (principal == null) return RequestContext.ANONYMOUS;
		if (isPublicPrincipal(principal)) {
			if (!auth.isPublicAccessEnabled()) throw new AuthException(PUBLIC_ACCESS_OFF);
			AString publicDID = publicPrincipal();
			return RequestContext.unattended(publicDID, auth.getPublicScope(publicDID));
		}
		if (covia.grid.Principals.isAgentDID(principal) || covia.adapter.AAdapter.path(this, principal) != null) {
			return RequestContext.unattended(principal, Vectors.empty());
		}
		return RequestContext.unattended(principal, null);
	}

	/**
	 * The context of a request an in-process caller, trusted code acting in
	 * the principal's own context, makes as {@code principal}, or presenting
	 * access token {@code token}: as it acts now ({@link #context(AString)},
	 * {@link #tokenContext}), with the principal that acts in it as its origin,
	 * the token's issuer for a token ({@link RequestContext#getOrigin()}). Only
	 * a caller that authenticated the request makes one, so that only such a
	 * request can be the user in person ({@link #inPersonDenial}). Its route
	 * starts where it entered: the token's record, or a direct start vouching
	 * for the principal, since no adapter carried it ({@link RequestContext#getRoute}).
	 *
	 * @param principal the authenticated caller, or null for anonymous
	 * @param token the access token's reference the request presented, or null
	 * @throws AuthException as {@link #context(AString)} or {@link #tokenContext}
	 */
	public RequestContext requestContext(AString principal, AMap<AString, ACell> token) {
		if (token != null) return tokenContext(token).asOrigin();
		RequestContext ctx = context(principal).asOrigin();
		if (ctx.getOrigin() == null) return ctx;
		return ctx.withRoute(Vectors.of(RequestContext.directRecord(ctx.getOrigin())));
	}

	/**
	 * The context of a request a door of the venue authenticated, with transport
	 * provenance on its first route record (AUTHORITY.md, Provenance): as
	 * {@link #requestContext(AString, AMap)}, except that a request without a
	 * token starts at a sign-in vouching for the principal, which says so of an
	 * anonymous caller. Only trusted ingress code supplies these facts;
	 * protocol and credential type are absent when unknown. This changes
	 * neither authority nor authentication evidence. No credential bytes,
	 * client-supplied labels or claims of human presence belong here.
	 */
	public RequestContext requestContext(AString principal, AMap<AString, ACell> token,
			AString transport, AString protocol, AString credentialType) {
		java.util.Objects.requireNonNull(transport, "transport");
		RequestContext ctx = (token != null) ? tokenContext(token).asOrigin() : signedIn(principal);
		AVector<ACell> route = ctx.getRoute();
		if (route == null || route.isEmpty()) return ctx;
		AMap<AString, ACell> first = RT.ensureMap(route.get(0));
		first = first.assoc(Fields.TRANSPORT, transport);
		RouteText.Builder text = RouteText.builder().text(", transport ").id(transport);
		if (protocol != null) {
			first = first.assoc(Fields.PROTOCOL, protocol);
			text.text(", protocol ").id(protocol);
		}
		if (credentialType != null) {
			first = first.assoc(Fields.CREDENTIAL_TYPE, credentialType);
		}
		AVector<ACell> previousText = RT.ensureVector(first.get(Fields.TEXT));
		first = first.assoc(Fields.TEXT, previousText.concat(text.build().parts()));
		return ctx.withRoute(route.assoc(0, first));
	}

	/** {@code principal}'s context as a door that authenticated it makes it: its origin, its route started at a sign-in. */
	private RequestContext signedIn(AString principal) {
		RequestContext ctx = context(principal).asOrigin();
		if (ctx.getOrigin() == null) return ctx;
		return ctx.via(RequestContext.SIGN_IN, Maps.empty(),
			isPublicPrincipal(ctx.getOrigin()) ? RequestContext.NOT_SIGNED_IN : RequestContext.SIGNED_IN);
	}

	/**
	 * The context {@code principal} acts under now for {@code owner}, whose
	 * record (a binding, say) names it: the owner itself; one of the owner's
	 * agents, as itself in the owner's namespace; or the public principal, which
	 * acts only as itself. The owner comes from the record, never from the
	 * principal's name.
	 *
	 * <p>An agent's context carries the agent, not a copy of its caps: each
	 * point of action reads its {@code config.caps} as they stand then
	 * ({@link #agentScope}), so narrowing or deleting an agent bounds work it
	 * already has running. An agent acts with its controller's authority
	 * narrowed by those caps ({@link #agentContext}).</p>
	 *
	 * @throws AuthException for any other principal, or for the public principal
	 *         while public access is off
	 */
	public RequestContext context(AString owner, AString principal) {
		if (principal == null || principal.equals(owner) || isPublicPrincipal(principal)) {
			return context(principal);
		}
		AString agentId = agentIdIn(owner, principal);
		if (agentId == null) throw new AuthException(FOREIGN_PRINCIPAL.formatted(principal, owner));
		return agentContext(owner, agentId, Set.of());
	}

	/**
	 * Agent {@code agentId} as it acts now: in its owner's namespace, with its
	 * controller's authority narrowed by its caps. A controller's authority is
	 * what its own request would hold ({@link #context(AString, AString)}),
	 * the owner's included: unrestricted in its namespace for a user, the
	 * public caps for the public principal. Its owner's agents narrow one
	 * scope along the chain of controllers, read at each point of action. A
	 * controller from another account holds nothing of the owner's own, so the
	 * context holds the caps along the chain within the account and each check
	 * works out that controller's authority ({@link #authorityFrame}). A chain
	 * of controllers that loops within the account has no authority at its
	 * root, so grants nothing.
	 *
	 * <p>What control gives is not narrowed by the controller's own caps
	 * ({@link #withControl}), and an agent under that controller has it within
	 * its own caps.</p>
	 *
	 * @param seen the agents already on this chain of controllers
	 * @throws AuthException when a controller on the chain could not act now
	 */
	private RequestContext agentContext(AString owner, AString agentId, Set<AString> seen) {
		RequestContext agent = RequestContext.ofAgent(owner, agentId);
		AString self = covia.grid.Principals.agentDID(owner, agentId);
		RequestContext.ScopeSource caps = resource -> withControl(agentScope(owner, agentId), self, resource, owner);
		Agent state = getAgent(owner, agentId);
		AString controller = (state == null) ? owner : state.getController();

		Set<AString> chain = new HashSet<>(seen);
		chain.add(self);
		if (chain.contains(controller)) return agent.readingScope(resource -> Vectors.empty());

		AString controllerOwner = covia.grid.Principals.isAgentDID(controller)
			? covia.grid.Principals.userOf(controller) : controller;
		AString controllerAgent = agentIdIn(controllerOwner, controller);
		RequestContext bound = (controllerAgent != null)
			? agentContext(controllerOwner, controllerAgent, chain)
			: context(controllerOwner, controller);
		if (controllerOwner.equals(owner)) {
			return agent.readingScope(resource -> withControl(
				CapabilityChecker.intersect(agentScope(owner, agentId), owner, bound.scopeFor(resource), owner),
				self, resource, owner));
		}
		// Checked above that it can act now; its authority is worked out at each check
		return agent.readingScope(caps);
	}

	/** Why an agent whose controllers leave its account and lead back acts with no authority; the agent follows. */
	public static final String CONTROLLERS_LOOP = "Agent %s acts with no authority: its controllers lead back to it";

	/**
	 * The frame whose authority decides what {@code ctx} may do. For an agent
	 * whose controllers lead out of its account, that is the first controller
	 * outside it, as it acts now, narrowed by the caps of the agents on the way
	 * and by what narrows {@code ctx} ({@link #agentContext}). It is worked out
	 * from the agents' records at each check, as their caps are, and holds the
	 * request's invocation, since capability gates rule on it. For any other
	 * request it is {@code ctx} itself. Checks run against it on resources
	 * resolved in {@code ctx}'s namespace ({@link RequestContext#inNamespace}).
	 *
	 * @throws AuthException when a controller on the chain could not act now,
	 *         or the chain leaves the account and leads back to it
	 */
	public RequestContext authorityFrame(RequestContext ctx) {
		if (ctx == null) return null;
		AString owner = ctx.getUserDID();
		AString agentId = agentIdIn(owner, ctx.getAuthorityDID());
		if (agentId == null) return ctx;
		RequestContext outside = outsideController(owner, agentId, new HashSet<>(), false);
		return (outside == null) ? ctx : ctx.actingAs(outside.narrowedAs(ctx));
	}

	/**
	 * The first controller outside {@code owner}'s account on agent
	 * {@code agentId}'s chain, as it acts now and as one frame, or null when the
	 * chain stays in the account. A controller that is itself an agent acts as
	 * {@link #authorityFrame} has it.
	 *
	 * @param seen the agents already on this chain
	 * @param entered whether {@code owner}'s account was entered from another's
	 */
	private RequestContext outsideController(AString owner, AString agentId, Set<AString> seen, boolean entered) {
		AString self = covia.grid.Principals.agentDID(owner, agentId);
		if (!seen.add(self)) {
			// Within one account its context grants nothing; a chain that left it has no frame to act with
			if (entered) throw new AuthException(CONTROLLERS_LOOP.formatted(self));
			return null;
		}
		Agent state = getAgent(owner, agentId);
		AString controller = (state == null) ? owner : state.getController();
		AString controllerOwner = covia.grid.Principals.isAgentDID(controller)
			? covia.grid.Principals.userOf(controller) : controller;
		AString controllerAgent = agentIdIn(controllerOwner, controller);
		if (controllerOwner.equals(owner)) {
			return (controllerAgent == null) ? null : outsideController(owner, controllerAgent, seen, false);
		}
		if (controllerAgent == null) return context(controllerOwner, controller);
		RequestContext agent = agentContext(controllerOwner, controllerAgent, seen);
		RequestContext further = outsideController(controllerOwner, controllerAgent, seen, true);
		return (further == null) ? agent : further.narrowedAs(agent);
	}

	/**
	 * Agent {@code agentId}'s capability scope as it stands now: its
	 * {@code config.caps}, with {@code n/} naming its own notes, unrestricted
	 * without them, and none once the agent is gone or terminated.
	 */
	AVector<ACell> agentScope(AString owner, AString agentId) {
		Agent agent = getAgent(owner, agentId);
		return (agent == null) ? Vectors.empty()
			: CapabilityChecker.inAgent(RT.ensureVector(RT.getIn(agent.getConfig(), Config.CAPS)), agentId);
	}

	/**
	 * {@code scope} with what {@code principal} has by control for a check on
	 * {@code resource}: all of the namespace of an agent it controls. A controller
	 * has authority over its agents' namespaces whatever its own caps say, so this
	 * joins the scope rather than narrowing it. It is worked out for the resource
	 * being checked, so nothing lists the agents a principal controls.
	 *
	 * @param owner the namespace a bare {@code resource} is in
	 */
	private AVector<ACell> withControl(AVector<ACell> scope, AString principal, AString resource, AString owner) {
		if (scope == null) return null;
		AgentPlace place = AgentPlace.of(resource, owner);
		return (place != null && controls(principal, place))
			? scope.conj(Capability.create(place.address(), Capability.TOP)) : scope;
	}

	/**
	 * The namespace of agent {@code agentId} in {@code owner}'s record,
	 * {@code <owner>/g/<agentId>/}. It is not what is held under the agent's own
	 * DID, such as its keyring, which is the agent's alone.
	 */
	private record AgentPlace(AString owner, AString agentId) {
		/** The agent namespace {@code resource} lies in, a bare path being in {@code owner}'s; null when it lies in none. */
		static AgentPlace of(AString resource, AString owner) {
			if (resource == null) return null;
			String value = CapabilityChecker.canonicalResource(resource.toString(), owner);
			if (value == null || !value.startsWith("did:")) return null;
			int slash = value.indexOf('/');
			if (slash < 0 || !value.startsWith(Namespace.G + "/", slash + 1)) return null;
			int start = value.indexOf('/', slash + 1) + 1;
			int end = value.indexOf('/', start);
			String id = (end < 0) ? value.substring(start) : value.substring(start, end);
			return id.isEmpty() ? null : new AgentPlace(Strings.create(value.substring(0, slash)), Strings.create(id));
		}

		AString address() {
			return Strings.create(owner + "/" + Namespace.G + "/" + agentId + "/");
		}
	}

	/**
	 * Whether {@code principal} controls the agent at {@code place}: it is that
	 * agent's controller, or the controller of an agent on the chain above it.
	 */
	private boolean controls(AString principal, AgentPlace place) {
		if (principal == null) return false;
		Set<AString> seen = new HashSet<>();
		AString owner = place.owner();
		AString agentId = place.agentId();
		while (true) {
			Agent state = getAgent(owner, agentId);
			AString controller = (state == null) ? null : state.getController();
			if (controller == null) return false;
			if (controller.equals(principal)) return true;
			if (!seen.add(controller) || !covia.grid.Principals.isAgentDID(controller)) return false;
			owner = covia.grid.Principals.userOf(controller);
			agentId = agentIdIn(owner, controller);
			if (agentId == null) return false;
		}
	}

	/** Whether the request's caller or namespace controls the agent {@code resource} belongs to. */
	private boolean controlsAgentAt(RequestContext ctx, AString resource) {
		AgentPlace place = AgentPlace.of(resource, ctx.getUserDID());
		return place != null && (controls(ctx.getAuthorityDID(), place) || controls(ctx.getUserDID(), place));
	}

	/**
	 * The context {@code principal} acts under now in {@code owner}'s account,
	 * presenting {@code proofs}, as a live request of its own would: the
	 * owner, one of its agents or the public principal as
	 * {@link #context(AString, AString)}. A recorded request, such as a
	 * scheduled event, is rebuilt this way when it runs.
	 *
	 * @throws AuthException as {@link #context(AString, AString)}, or when
	 *         {@code principal} does not act in that account
	 *         ({@link #NOT_IN_ACCOUNT})
	 */
	public RequestContext context(AString owner, AString principal, AVector<ACell> proofs) {
		boolean own = principal == null || principal.equals(owner) || isPublicPrincipal(principal)
			|| agentIdIn(owner, principal) != null;
		if (!own) throw new AuthException(NOT_IN_ACCOUNT.formatted(principal, owner));
		RequestContext ctx = context(owner, principal);
		return (proofs == null) ? ctx : ctx.withProofs(proofs);
	}

	/**
	 * Refusal of work recorded in an account its principal does not act in, as
	 * work an {@code admin/sudo} delegate left before that acted as the user
	 * is: the principal and the account.
	 */
	public static final String NOT_IN_ACCOUNT = "%s does not act in the account of %s, so work kept there cannot act as it";

	/**
	 * The state of {@code principal} acting with its own authority,
	 * unnarrowed and presenting nothing, as work the venue schedules for a
	 * principal keeps ({@link #stateOf(RequestContext)}).
	 */
	public static AMap<AString, ACell> stateOf(AString principal) {
		return Maps.of(Fields.FRAME, Maps.of(Fields.AUTHORITY, principal));
	}

	/**
	 * The state that work continuing from {@code ctx} keeps, so that it acts
	 * again with the same authority (AUTHORITY.md, A job's state): the frame
	 * as {@link Fields#FRAME}, stored whole, its {@code authority} and its
	 * {@code caller} if it has one, so that caller means only the frame's;
	 * what narrows that authority, the access token as {@link Fields#TOKEN} or
	 * the callable whose call it is as {@link Fields#CALLABLE}; and the grants
	 * the request presented as {@link Fields#PROOFS}. It holds principals and
	 * references, never authority worked out from them: an agent's is worked
	 * out from its record each time it acts ({@link #authorityFrame}), so
	 * nothing of its controller is kept. {@link #contextOf} rebuilds the
	 * context.
	 *
	 * <p>Job entries and scheduled events store this shape, so renaming a key
	 * needs a migration: work stored under the old key would resume without
	 * the narrowing it records.</p>
	 *
	 * @return the state, or null when {@code ctx} acts as nobody
	 */
	public static AMap<AString, ACell> stateOf(RequestContext ctx) {
		if (ctx == null || ctx.getAuthorityDID() == null) return null;
		AMap<AString, ACell> frame = Maps.of(Fields.AUTHORITY, ctx.getAuthorityDID());
		if (ctx.getCaller() != null) frame = frame.assoc(Fields.CALLER, ctx.getCaller());
		AMap<AString, ACell> state = Maps.of(Fields.FRAME, frame);
		AMap<AString, ACell> callable = ctx.getCallable();
		if (callable != null) {
			state = state.assoc(Fields.CALLABLE, callable);
		} else {
			AMap<AString, ACell> token = presentedToken(ctx);
			if (token != null) state = state.assoc(Fields.TOKEN, token);
		}
		AVector<ACell> proofs = ctx.getProofs();
		if (proofs != null && !proofs.isEmpty()) state = state.assoc(Fields.PROOFS, proofs);
		return state;
	}

	/** Why a request may not change an agent another principal controls; the agent and its controller follow. */
	public static final String NOT_CONTROLLERS = "Changing %s needs the authority of its controller, %s";

	/** Why a request may not make a principal an agent's controller; the principal follows. */
	public static final String CONTROLLER_NOT_HELD = "Cannot make %s an agent's controller: the request does not hold its authority";

	/**
	 * Whether {@code ctx} acts with {@code principal}'s whole authority, as
	 * making it an agent's controller, or changing an agent it controls, needs.
	 * The authority the request acts with ({@link #authorityFrame})
	 * must be that principal, an identity it signs in as, or its owner if it is
	 * an agent; acting in a namespace that is root of it counts only with an
	 * unrestricted scope. So a user holds its own and its agents' authority, an
	 * agent its own, and a capped agent not its owner's or a sibling's. A
	 * delegate under {@code admin/sudo} acts as its target, so holds what the
	 * target holds.
	 *
	 * <p>A request made as an agent holds that agent's authority, however it is
	 * derived, and its owner's only when it acts with its own authority and
	 * nothing narrows it. The authority of a controller it derives from is
	 * narrowed by the agent's caps, so is not that controller's whole
	 * authority. Its harness ({@link #harnessContext}) is its controller's
	 * frame, so holds what the controller's own request would.</p>
	 *
	 * <p>A request an access token or a callable narrows holds it only when
	 * their caps are unrestricted.</p>
	 */
	public boolean holdsAuthorityOf(RequestContext ctx, AString principal) {
		return actsWithAuthorityOf(ctx, principal) && narrowingsUnrestricted(ctx);
	}

	/**
	 * Whether what narrows {@code ctx}, every access token on it and the
	 * callable whose call it is, leaves it all of the authority it acts with:
	 * each stands and its caps are unrestricted. True when nothing narrows it.
	 */
	private boolean narrowingsUnrestricted(RequestContext ctx) {
		AMap<AString, ACell> called = ctx.getCallable();
		if (called != null) {
			Callable callable = resolveCallable(called);
			if (callable == null || !callable.caps().isUnrestricted()) return false;
		}
		for (ACell held : ctx.getTokens()) {
			AccessToken token = resolveToken(RT.ensureMap(held));
			if (token == null || !token.caps().isUnrestricted()) return false;
		}
		return true;
	}

	/** Refusal of caps beyond what the request giving them may do itself; the first such cap follows. */
	public static final String CAPS_BEYOND_GIVER = "Caps may give no more than the request giving them may do itself, "
		+ "and this request may not do: ";

	/**
	 * Why {@code ctx} may not give {@code caps} to an access token or callable
	 * it creates or changes, or null when it may. What it makes has no link to
	 * the request, so each cap must lie within what the request may do itself:
	 * the authority it acts with as its token, its callable or its agent's caps
	 * narrow it, never widened by grants it presents
	 * ({@link #authorityFrame}). A request nothing narrows may
	 * give any caps. A caveated cap the request holds counts for nothing here,
	 * since no gate can be evaluated, so caps it covers are refused rather than
	 * stored.
	 *
	 * @param caps the caps as {@link covia.lattice.Caps#parse} reads them; null for unrestricted
	 */
	public String capsDenial(RequestContext ctx, AVector<ACell> caps) {
		RequestContext holder = authorityFrame(ctx);
		if (holder.scopeFor(null) == null) return null;
		if (caps == null) return CAPS_BEYOND_GIVER + Caps.UNRESTRICTED;
		AString namespace = ctx.getUserDID();
		for (long i = 0; i < caps.count(); i++) {
			Cap cap = Cap.of(RT.ensureMap(caps.get(i)));
			String with = CapabilityChecker.canonicalResource((cap.with() == null) ? "" : cap.with().toString(), namespace);
			AString resource = Strings.create(with);
			if (CapabilityChecker.allows(holder.scopeFor(resource), resource, cap.can(), holder.getUserDID()) != null) {
				return CAPS_BEYOND_GIVER + caps.get(i);
			}
		}
		return null;
	}

	/** Refusal of an act only the user may do in person. */
	public static final String NOT_IN_PERSON = "Only the user in person may do this: not an agent, not another "
		+ "principal acting for the user, and not work the venue carries on later";

	/**
	 * What a gate is told of the request making the use it rules on (UCAN.md
	 * §3.3, "Capability gates"), in AUTHORITY.md's terms: the principal whose
	 * {@code authority} applies, the {@code caller} that called into it and the
	 * {@code origin} it authenticated as, each when there is one; its
	 * {@code entry}, how it started ({@link Provenance#entry});
	 * {@code narrowed}, true, when an access token or a callable narrows it;
	 * {@code inPerson}, true, when its authority is a user present in person
	 * ({@link #inPersonDenial}); and {@code direct}, true, when that user acts
	 * directly ({@link #actsDirectlyAs}). A gate takes those two from here and
	 * never works them out from the principals, which do not say who acted on
	 * the way.
	 *
	 * <p>The owner of the resource being acted on is also told which of its own
	 * tokens and callable those are, by path, as {@code tokens} and
	 * {@code callable}. Another principal's are counted by {@code narrowed}
	 * alone, so a gate never learns the names of tokens that are not its
	 * resource's owner's.</p>
	 *
	 * @param resource the resource the use is on; a bare path is in the
	 *                 namespace the request acts in
	 */
	public AMap<AString, ACell> requestFacts(RequestContext ctx, AString resource) {
		AMap<AString, ACell> facts = Maps.empty();
		if (ctx == null) return facts;
		if (ctx.getAuthorityDID() != null) facts = facts.assoc(Fields.AUTHORITY, ctx.getAuthorityDID());
		if (ctx.getCaller() != null) facts = facts.assoc(Fields.CALLER, ctx.getCaller());
		if (ctx.getOrigin() != null) facts = facts.assoc(Fields.ORIGIN, ctx.getOrigin());
		AString entry = Provenance.entry(ctx.getRoute());
		if (entry != null) facts = facts.assoc(Fields.ENTRY, entry);
		if (inPersonDenial(ctx) == null) facts = facts.assoc(Fields.IN_PERSON, CVMBool.TRUE);
		if (actsDirectlyAs(ctx, ctx.getAuthorityDID())) facts = facts.assoc(Fields.DIRECT, CVMBool.TRUE);

		AVector<ACell> tokens = ctx.getTokens();
		AMap<AString, ACell> callable = ctx.getCallable();
		if (tokens.isEmpty() && callable == null) return facts;
		facts = facts.assoc(Fields.NARROWED, CVMBool.TRUE);
		AString owner = ownerOf(resource);
		if (owner == null) owner = ctx.getUserDID();
		AVector<ACell> own = Vectors.empty();
		for (ACell token : tokens) {
			AString name = ownName(RT.ensureMap(token), owner);
			if (name != null) own = own.conj(Strings.create(owner + "/" + TokenAdapter.resource(name)));
		}
		if (!own.isEmpty()) facts = facts.assoc(Fields.TOKENS, own);
		AString called = ownName(callable, owner);
		if (called != null) facts = facts.assoc(Fields.CALLABLE, CallableAdapter.resource(owner, called));
		return facts;
	}

	/** The name of the token or callable {@code reference} names, when {@code owner} owns it; otherwise null. */
	private static AString ownName(AMap<AString, ACell> reference, AString owner) {
		if (reference == null || owner == null || !owner.equals(reference.get(Fields.OWNER))) return null;
		return RT.ensureString(reference.get(Fields.NAME));
	}

	/**
	 * Why {@code ctx} is not the user in person, or null when it is: the
	 * principal whose authority applies is a user acting in its own account,
	 * that user is the request's origin
	 * ({@link RequestContext#getOrigin()}), and the request has been that
	 * user's all the way here, every record of its route vouching for them
	 * ({@link Provenance#namesOnly}). So an agent, the public principal,
	 * another principal's call into a callable, a call an agent or another
	 * principal's callable made on the way, a delegate under
	 * {@code admin/sudo} and work resumed from what a job or event kept are
	 * each refused. An act that needs the user present, such as answering
	 * their approval requests, asks this beside its authority check.
	 */
	public String inPersonDenial(RequestContext ctx) {
		AString authority = (ctx == null) ? null : ctx.getAuthorityDID();
		if (authority == null || isPublicPrincipal(authority)) return NOT_IN_PERSON;
		if (!authority.equals(ctx.getUserDID())) return NOT_IN_PERSON;
		if (!authority.equals(ctx.getOrigin())) return NOT_IN_PERSON;
		if (!Provenance.namesOnly(ctx.getRoute(), authority)) return NOT_IN_PERSON;
		return null;
	}

	/**
	 * Whether {@code ctx} acts with {@code principal}'s authority, however an
	 * access token, a callable or an agent's caps narrow it: as
	 * {@link #holdsAuthorityOf(RequestContext, AString)}, setting the caps of
	 * its token or callable aside. Such a request may hand that authority on
	 * within what it may do itself ({@link #capsDenial}), as the issuer of a
	 * token or callable.
	 */
	public boolean actsWithAuthorityOf(RequestContext ctx, AString principal) {
		if (ctx == null || principal == null) return false;
		AString caller = ctx.getAuthorityDID();
		RequestContext authority = authorityFrame(ctx);
		if (actsAsOwnAgent(ctx)) {
			if (isRootOf(caller, principal)) return true;
			return authority == ctx && ctx.getCaps() == null && isRootOf(ctx.getUserDID(), principal);
		}
		if (isRootOf(authority.getAuthorityDID(), principal)) return true;
		return authority.getCaps() == null && isRootOf(authority.getUserDID(), principal);
	}

	/** The access token that carried {@code ctx}, which narrows it, or null when none did. */
	static AMap<AString, ACell> presentedToken(RequestContext ctx) {
		AVector<ACell> tokens = ctx.getTokens();
		return tokens.isEmpty() ? null : RT.ensureMap(tokens.get(tokens.count() - 1));
	}

	/**
	 * The principal whose authority {@code ctx} acts with, which an agent it
	 * creates or forks takes for its controller: an agent acting in its owner's
	 * namespace, whatever its authority derives from, so that what it creates
	 * stays within it; the authority's own principal when it acts in its own
	 * namespace; and otherwise the namespace it acts in.
	 */
	public static AString actingPrincipal(RequestContext ctx) {
		if (actsAsOwnAgent(ctx)) return ctx.getAuthorityDID();
		AString caller = ctx.getAuthorityDID();
		AString user = ctx.getUserDID();
		if (caller == null || caller.equals(user) || agentIdIn(user, caller) != null) return caller;
		return user;
	}

	/**
	 * Whether {@code ctx}'s caller is one of the agents of the namespace it acts
	 * in, acting with authority it has as that agent, however derived. Never in
	 * a callable's call, whose caller is only the invoker and whose authority is
	 * the callable's.
	 */
	private static boolean actsAsOwnAgent(RequestContext ctx) {
		return ctx.getCallable() == null && agentIdIn(ctx.getUserDID(), ctx.getAuthorityDID()) != null;
	}

	/**
	 * The context agent {@code agentId}'s harness runs under: its controller's
	 * frame as that principal's own request would hold it now
	 * ({@link #context(AString, AString)}), the owner's included, driving the
	 * agent's execution ({@link RequestContext#inExecution}). So the jobs the
	 * harness starts, such as its model calls, record the controller and are
	 * kept in its account, and names in the agent's configuration resolve in
	 * the controller's namespace. An agent controller's authority is narrowed
	 * by its caps at each check and is none once it is gone. A cycle has no
	 * caller. The agent's tool calls run as the agent ({@link #stepContext}),
	 * and what is held under the agent's own DID, such as its keyring, is the
	 * agent's, so the harness does not reach it.
	 *
	 * @throws AuthException when the controller could not act now
	 */
	public RequestContext harnessContext(AString owner, AString agentId) {
		Agent agent = getAgent(owner, agentId);
		AString controller = (agent == null) ? owner : agent.getController();
		AString controllerOwner = covia.grid.Principals.isAgentDID(controller)
			? covia.grid.Principals.userOf(controller) : controller;
		return context(controllerOwner, controller)
			.inExecution(new RequestContext.ExecutionScope(owner, agentId, null, null, null, -1L, null));
	}

	/**
	 * The context work kept in {@code account} acts in again, from the state
	 * it keeps ({@link #stateOf}), worked out as everything in it stands now:
	 * the frame's authority as {@link #context(AString, AString, AVector)}
	 * makes it, presenting the kept grants, narrowed by the access token it
	 * names; or, for a callable's call, the call's frame as the callable
	 * stands, called by the frame's caller. Nothing about how the frame was
	 * entered is checked again. Work that goes on this way is never anyone in
	 * person, so the context has no origin ({@link #inPersonDenial}).
	 *
	 * @throws AuthException when the state names no frame ({@link #NO_FRAME}),
	 *         or as {@link #context(AString, AString, AVector)} for its authority
	 */
	public RequestContext contextOf(AString account, AMap<AString, ACell> state) {
		AMap<AString, ACell> frame = (state == null) ? null : RT.ensureMap(state.get(Fields.FRAME));
		AString authority = (frame == null) ? null : RT.ensureString(frame.get(Fields.AUTHORITY));
		if (authority == null) throw new AuthException(NO_FRAME);
		// Work a callable's call left running: the call's frame as it stands now, called by whoever called it
		AMap<AString, ACell> callable = RT.ensureMap(state.get(Fields.CALLABLE));
		if (callable != null) {
			return callFrame(callable).calledBy(RT.ensureString(frame.get(Fields.CALLER))).withoutOrigin();
		}
		RequestContext ctx = context(account, authority, RT.ensureVector(state.get(Fields.PROOFS)));
		return narrowedByToken(ctx, RT.ensureMap(state.get(Fields.TOKEN))).withoutOrigin();
	}

	/** Refusal of work whose kept state names no frame to act in. */
	public static final String NO_FRAME = "The work keeps no state naming whose authority it acts with, so it cannot act again";

	// ========== Access tokens (ACCESS_TOKENS.md) ==========

	/** Why a request an access token narrowed may not go on; the token's name follows. */
	public static final String TOKEN_NOT_STANDING = "The access token no longer stands (deleted, expired or replaced): ";

	/** The venue's access tokens, or null while the token adapter is not running. */
	public AccessTokens tokens() {
		return (getAdapter(TokenAdapter.NAME) instanceof TokenAdapter adapter) ? adapter.tokens() : null;
	}

	/** The token {@code reference} names, while it stands; otherwise null. */
	public AccessToken resolveToken(AMap<AString, ACell> reference) {
		AccessTokens tokens = tokens();
		return (tokens == null || reference == null) ? null : tokens.resolve(reference, currentTimestamp().longValue());
	}

	/**
	 * The context a request presenting access token {@code reference} acts under
	 * now: its issuer as that principal acts in the token's namespace
	 * ({@link #context(AString, AString)}), narrowed by the token's caps, read
	 * at each point of action. A token that later stops standing narrows to
	 * nothing. The request starts with the token, so its route's first record is
	 * the token's reference, vouching for its issuer; the venue never knows who
	 * holds a token, and the record says so.
	 *
	 * @throws AuthException when the token does not stand now, or its issuer could not act
	 */
	public RequestContext tokenContext(AMap<AString, ACell> reference) {
		AccessToken token = resolveToken(reference);
		if (token == null) throw new AuthException(TOKEN_NOT_STANDING + RT.getIn(reference, Fields.NAME));
		AString name = RT.ensureString(reference.get(Fields.NAME));
		return narrowedByToken(context(token.owner(), token.issuer()), reference).via(TOKEN_ADAPTER, reference,
			covia.venue.RouteText.builder().text("access token ")
				.ref(token.owner(), (name == null) ? null : Strings.create("x/token/" + name))
				.text(", held by someone the venue does not know").build());
	}

	private static final AString TOKEN_ADAPTER = Strings.intern(TokenAdapter.NAME);

	/** {@code ctx} narrowed by the caps of {@code token}, read at each point of action; unchanged when there is no token. */
	private RequestContext narrowedByToken(RequestContext ctx, AMap<AString, ACell> token) {
		if (token == null) return ctx;
		return ctx.withToken(token, resource -> {
			AccessToken current = resolveToken(token);
			return (current == null) ? Vectors.empty() : current.caps().scope();
		}, RT.ensureString(token.get(Fields.OWNER)));
	}

	// ========== Rules (RULES.md) ==========

	/**
	 * Why a rule on {@code resource} refuses this use, or null when the use
	 * satisfies every rule that applies. The rules are those the resource's
	 * owner has placed on its account's resources, asked of every request but
	 * the owner's own direct one ({@link #actsDirectlyAs}), once its grants
	 * and what narrows it allow the use: a rule never authorises.
	 *
	 * <p>A rule's gate is told the use and the request
	 * ({@link #requestFacts}) and runs with the owner's authority. Within a
	 * gate's own evaluation none can run, so a gated rule refuses there; a
	 * question asked before the invocation's input exists
	 * ({@link #authorityMayCover}) counts each as passing.</p>
	 *
	 * @param resource the resource the use is on, as {@code ctx} names it
	 */
	public String ruleDenial(RequestContext ctx, AString resource, AString ability, AString destination) {
		if (ctx == null || resource == null || ability == null) return null;
		AString named = ruleResource(resource, ctx.getUserDID());
		AString owner = ownerOf(named);
		if (owner == null || actsDirectlyAs(ctx, owner)) return null;
		AVector<ACell> rules = rulesOf(owner);
		ACell admission = admissionRule(named, ability);
		if (admission != null) rules = rules.conj(admission);
		if (rules.isEmpty()) return null;
		CapabilityGate gate = ctx.gatesPending() ? (gateOp, args, use) -> null
			: ctx.isGateEvaluation() ? null
			: (gateOp, args, use) -> jobs().evaluateRuleGate(gateOp, args, use, ctx, owner);
		return CapabilityChecker.ruleDenial(rules, named, ruleAbilities(named, owner, ability), owner,
			new CapabilityGate.Use(ctx.getOp(), ctx.getInvocationInput(), ctx.getAuthorityDID(), named, ability, destination), gate);
	}

	/**
	 * The abilities whose rules a use of {@code ability} on {@code named}
	 * must satisfy: its own and, where it reads {@code owner}'s assets, the
	 * other ability that reads them. An asset's metadata is read with
	 * {@code asset/read} or {@code crud/read}, so a rule on either binds both:
	 * a data read of the assets or of what contains them is a read of an
	 * asset, and a read of an asset is a data read there.
	 */
	private static List<AString> ruleAbilities(AString named, AString owner, AString ability) {
		AString assets = Strings.create(owner + "/" + Namespace.A);
		boolean within = Capability.resourceCovers(assets, named);
		if ((within || Capability.resourceCovers(named, assets)) && Capability.abilityCovers(ability, Capability.CRUD_READ)) {
			return List.of(ability, Abilities.ASSET_READ);
		}
		if (within && Capability.abilityCovers(ability, Abilities.ASSET_READ)) return List.of(ability, Capability.CRUD_READ);
		return List.of(ability);
	}

	/**
	 * Whether {@code ctx} is {@code owner} acting directly as themselves: in
	 * person ({@link #inPersonDenial}), with nothing narrowing their
	 * authority, and carried by nothing, its route being its own start alone
	 * ({@link Provenance#isUncarried}). Such a request is not bound by the
	 * rules its owner has set (RULES.md). One that came through an access
	 * token, a callable's call, a schedule or any other carrier is, whatever
	 * the context it runs in holds, and so is one under caps.
	 */
	public boolean actsDirectlyAs(RequestContext ctx, AString owner) {
		return ctx != null && owner != null && owner.equals(ctx.getAuthorityDID())
			&& inPersonDenial(ctx) == null && !ctx.isNarrowed() && ctx.getCaps() == null
			&& Provenance.isUncarried(ctx.getRoute());
	}

	/**
	 * Whether {@code ctx} may set, change or lift a rule of {@code owner}'s:
	 * it holds {@code rule/manage} on that account's rules and satisfies the
	 * rule on them, which an account starts with letting only its owner
	 * acting directly through ({@link RuleAdapter#startingRules}). So nothing
	 * a rule binds lifts it unless the owner has said it may (RULES.md). A
	 * change that would lift what an agent's config states as a rule asks
	 * this too ({@link Admission#opens}).
	 */
	public boolean mayChangeRulesOf(RequestContext ctx, AString owner) {
		return ctx != null && owner != null
			&& authorityCovers(ctx, Strings.create(owner + "/" + RuleAdapter.RULES_RESOURCE), Abilities.RULE_MANAGE);
	}

	/** Refusal to make another way to act as an agent; the agent's DID follows, twice. */
	public static final String NOT_ITS_OWN = "Only %s itself, its owner acting directly, or a caller its owner's rules let "
		+ "change them, makes another way to act as %s";

	/**
	 * Why {@code ctx} may not make another way to act as {@code principal},
	 * such as an access token that is it, an agent it controls or a change to
	 * what a token or callable of its does, or null when it may. A rule may list an agent, and whatever acts as that agent is
	 * then let through too, so making such a way for an agent the request is
	 * not itself is as much as changing its account's rules and asks the same
	 * ({@link #mayChangeRulesOf}): no broad grant makes an unlisted principal
	 * a listed one (RULES.md). A user is listed by no rule that its agents and
	 * tokens do not pass already, so this refuses none for one; what guards a
	 * user's own bearer is its adapter's.
	 */
	public String standInDenial(RequestContext ctx, AString principal) {
		if (principal == null || !covia.grid.Principals.isAgentDID(principal)) return null;
		if (ctx != null && principal.equals(actingPrincipal(ctx))) return null;
		if (mayChangeRulesOf(ctx, accountOf(principal))) return null;
		return NOT_ITS_OWN.formatted(principal, principal);
	}

	/**
	 * The starting rules each registered adapter declares, by the adapter's
	 * name, from its registration until it is removed: stopping or restarting
	 * an adapter changes nothing here. Written under the engine monitor.
	 */
	private final ConcurrentHashMap<String, AMap<AString, ACell>> declaredRules = new ConcurrentHashMap<>();

	/** Every adapter's starting rules as one map, replaced whole when {@link #declaredRules} changes. */
	private volatile AMap<AString, ACell> startingRules = Maps.empty();

	/**
	 * The rules every account starts with, by name: those each registered
	 * adapter declares on what it guards ({@link AAdapter#startingRules}),
	 * whether it is running or not, so that stopping one adapter lifts no
	 * guard another relies on. An account holding a rule of one's name is
	 * bound by its own instead ({@link #rulesOf}).
	 */
	public AMap<AString, ACell> startingRules() {
		return startingRules;
	}

	/** Records the starting rules of {@code adapter}, now registered, or forgets those of a removed one. Caller holds the engine monitor. */
	private void declareRules(String name, AAdapter adapter) {
		AMap<AString, ACell> rules = (adapter == null) ? null : adapter.startingRules();
		if (rules == null || rules.isEmpty()) declaredRules.remove(name);
		else declaredRules.put(name, rules);
		AMap<AString, ACell> all = Maps.empty();
		for (AMap<AString, ACell> declared : declaredRules.values()) all = all.merge(declared);
		startingRules = all;
	}

	/** The rule adapter's state in the venue, bound on first use: where every account's own rules are read from. */
	private volatile AdapterState ruleState;

	private AdapterState ruleState() {
		AdapterState state = ruleState;
		if (state == null) ruleState = state = adapterState(RuleAdapter.NAME);
		return state;
	}

	/** Refusal to register an adapter whose starting rule another adapter declares already; the adapter, the rule and the other adapter follow. */
	public static final String STARTING_RULE_TAKEN = "Adapter %s declares the starting rule %s, which adapter %s declares already";

	/** Why {@code adapter} cannot be registered beside the others for the starting rules it declares, or null when it can. */
	private String startingRuleClash(AAdapter adapter) {
		AMap<AString, ACell> declared = adapter.startingRules();
		for (var other : declaredRules.entrySet()) {
			if (other.getKey().equals(adapter.getName())) continue;
			for (var entry : other.getValue().entrySet()) {
				if (declared.containsKey(entry.getKey())) {
					return STARTING_RULE_TAKEN.formatted(adapter.getName(), entry.getKey(), other.getKey());
				}
			}
		}
		return null;
	}

	/**
	 * The rules that bind uses of {@code owner}'s resources: those every
	 * account starts with ({@link #startingRules}), each as the owner has
	 * changed it ({@link #asStarted}), and those the owner has added. A stored
	 * rule binds while it is stored, whatever state the rule adapter is in:
	 * stopped, it changes none and its own gates cannot run, so a rule that
	 * names one refuses all but the owner acting directly.
	 */
	public AVector<ACell> rulesOf(AString owner) {
		AMap<AString, ACell> stored = RuleAdapter.stored(ruleState(), owner);
		AMap<AString, ACell> starting = startingRules();
		AVector<ACell> rules = Vectors.empty();
		for (var entry : starting.entrySet()) {
			if (!stored.containsKey(entry.getKey())) rules = rules.conj(entry.getValue());
		}
		for (var entry : stored.entrySet()) rules = rules.conj(asStarted(starting.get(entry.getKey()), entry.getValue()));
		return rules;
	}

	/**
	 * An account's own rule {@code own} as it binds, given the rule
	 * {@code starting} every account starts with under its name, or null for
	 * none. An account changes what a starting rule lets through, never what
	 * it guards: the resource and ability stay the starting rule's, so no
	 * change leaves the act unguarded.
	 */
	public static ACell asStarted(ACell starting, ACell own) {
		AMap<AString, ACell> rule = RT.ensureMap(own);
		if (starting == null || rule == null) return own;
		return rule.assoc(Capability.WITH, RT.getIn(starting, Capability.WITH)).assoc(Capability.CAN, RT.getIn(starting, Capability.CAN));
	}

	/**
	 * {@code resource} as rules name it (RULES.md, "one name for rules"): one name
	 * for each thing, in its account. An asset is {@code <owner>/a/<hash>}
	 * however it was referred to, a bare hash included. What an agent holds
	 * under its own DID lies beneath its place in its owner's account,
	 * {@code <owner>/g/<agentId>/…}, so a rule on the account or on the agent
	 * covers it. A use that names no resource is of the account. Anything
	 * else is its path in {@code namespace} or under the DID it names.
	 *
	 * @param namespace the account a bare {@code resource} is in
	 * @return the resource, or as given when it is in no account, as the
	 *         venue's {@code v/} view and a scheme reference are
	 */
	public static AString ruleResource(AString resource, AString namespace) {
		if (resource == null) return null;
		AString holder = ownerOf(resource);
		if (holder == null) holder = namespace;
		if (holder == null) return resource;
		AString account = covia.grid.Principals.isAgentDID(holder) ? covia.grid.Principals.userOf(holder) : holder;
		Hash asset = AssetAdapter.parseAssetId(resource);
		if (asset != null && account.equals(holder)) {
			return Strings.create(account + "/" + Namespace.A + "/" + asset.toHexString());
		}
		String bare = CapabilityChecker.canonicalResource(resource.toString(), null);
		if (bare.equals("v") || bare.startsWith("v/") || CapabilityChecker.isScheme(bare)) return resource;
		// A use that names no resource is of the account itself
		String named = bare.isEmpty() ? holder.toString() : CapabilityChecker.canonicalResource(resource.toString(), holder);
		if (account.equals(holder)) return named.equals(resource.toString()) ? resource : Strings.create(named);
		return Strings.create(account + "/" + Namespace.G + "/" + covia.grid.Principals.agentIdOf(holder)
			+ named.substring(holder.toString().length()));
	}

	/**
	 * Refuses a use that a rule on its resource refuses ({@link #ruleDenial}).
	 * {@link #requireAuthority} and {@link #requireLocalAccess} ask this
	 * themselves; an adapter that admits a use some other way, as a callable's
	 * gate does, asks it once the use is admitted.
	 *
	 * @throws RuleRefusedException when a rule refuses it
	 */
	public void requireRules(RequestContext ctx, AString resource, AString ability, AString destination) {
		String refused = ruleDenial(ctx, resource, ability, destination);
		if (refused != null) {
			throw new RuleRefusedException(refused, ruleResource(resource, ctx.getUserDID()), ability, ctx.getAuthorityDID());
		}
	}

	/**
	 * Requires a grant that names {@code ability} on {@code resource}, even
	 * from a request whose scope is unrestricted
	 * ({@link RequestContext#requireExplicitCapability}), and that the use
	 * satisfies the rules on the resource.
	 */
	public void requireExplicitAuthority(RequestContext ctx, AString resource, AString ability) {
		ctx.requireExplicitCapability(resource, ability);
		requireRules(ctx, resource, ability, null);
	}

	// ========== Callables (CALLABLES.md) ==========

	/** The callable {@code reference} names, while it stands; otherwise null, as while the callable adapter is not running. */
	public Callable resolveCallable(AMap<AString, ACell> reference) {
		return (reference != null && getAdapter(CallableAdapter.NAME) instanceof CallableAdapter adapter)
			? adapter.callables().resolve(reference) : null;
	}

	/**
	 * The context a call of callable {@code reference} acts in: the frame of
	 * its issuer as that principal acts in the callable's namespace
	 * ({@link #context(AString, AString)}), narrowed by its caps, read at each
	 * point of action, so a
	 * callable that no longer stands narrows it to nothing. {@code invoker}'s
	 * authority is the frame's caller and plays no other part; the call goes on
	 * with the invoker's job, cancellation and origin
	 * ({@link RequestContext#calledFrom}). What the call does is the issuer's:
	 * the jobs it starts record the issuer as their caller.
	 *
	 * @throws AuthException when the issuer could not act now
	 */
	public RequestContext callContext(RequestContext invoker, AMap<AString, ACell> reference) {
		return callFrame(reference).calledFrom(invoker);
	}

	/** The frame a call of callable {@code reference} runs in, as {@link #callContext} describes, before anyone enters it. */
	private RequestContext callFrame(AMap<AString, ACell> reference) {
		AString owner = RT.ensureString(reference.get(Fields.OWNER));
		Callable callable = resolveCallable(reference);
		RequestContext issuer = (callable == null) ? RequestContext.unattended(owner, Vectors.empty())
			: context(owner, callable.issuer());
		return issuer.withCallable(reference, resource -> {
			Callable current = resolveCallable(reference);
			return (current == null) ? Vectors.empty() : current.caps().scope();
		}, owner);
	}

	/**
	 * Whether what narrows the authority {@code ctx} acts with covers
	 * {@code (resource, ability)}: every access token on it, and the callable
	 * whose call it is, by their caps as they stand. What a request holds
	 * beyond its scope (a proof, an admission, the public scope, a callable's
	 * gate) reaches only that far. True when nothing narrows it.
	 */
	public boolean narrowingsCover(RequestContext ctx, AString resource, AString ability) {
		if (ctx == null) return false;
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) return narrowingsCover(frame, ctx.inNamespace(resource), ability);
		return narrowingsCover(ctx, resource, ability, null);
	}

	/** As above for a use that sends a value to {@code destination}, on a context acting with its own authority. */
	private boolean narrowingsCover(RequestContext ctx, AString resource, AString ability, AString destination) {
		if (!tokensCover(ctx, resource, ability, destination)) return false;
		AMap<AString, ACell> called = ctx.getCallable();
		if (called == null) return true;
		Callable callable = resolveCallable(called);
		if (callable == null) return false;
		AVector<ACell> caps = callable.caps().scope();
		return caps == null || ctx.denialUnder(caps, resource, ability, callable.owner(), destination) == null;
	}

	/**
	 * The context agent {@code agentId}'s step runs under: the agent itself as it
	 * stands now ({@link #context(AString, AString)}), carrying on {@code ctx}'s
	 * execution, still narrowed by the access tokens that narrow {@code ctx},
	 * so one that stops standing stops the step. A step runs only for an agent
	 * that exists, and only the agent's own run or its owner may make it act,
	 * with all of the authority it acts with: a request a restricted access
	 * token or callable narrows makes no agent act. The agent's own run is told
	 * by the execution it drives, which only the venue gives a request for that
	 * agent (its harness, its own acts, a request through its token and work
	 * they keep), never by who acts in it: the harness acts as the agent's
	 * controller. A call is never the agent's own run. A step's input never
	 * sets its authority. Its route is the driving request's with the agent's
	 * record added ({@link RequestContext#getRoute}).
	 *
	 * @throws AuthException when the caller may not make that agent act, or it does not exist
	 */
	public RequestContext stepContext(RequestContext ctx, AString agentId) {
		RequestContext.ExecutionScope execution = ctx.getExecutionScope();
		// A call is never the agent's own run, whatever frame it runs in
		boolean ownRun = ctx.getCallable() == null && agentId != null && agentId.equals(execution.agentId());
		AString owner = ownRun ? execution.ownerDID() : ctx.getUserDID();
		AString caller = ctx.getAuthorityDID();
		AString agentDID = (owner == null || agentId == null) ? null
			: covia.grid.Principals.agentDID(owner, agentId);
		if (agentDID == null || !(ownRun || (owner.equals(caller) && actsWithAuthorityOf(ctx, owner)))) {
			throw new AuthException(NOT_AGENTS_STEP.formatted(caller, agentId));
		}
		if (!narrowingsUnrestricted(ctx)) throw new AuthException(STEP_NARROWED.formatted(caller, agentId));
		if (getAgent(owner, agentId) == null) throw new AuthException(NO_SUCH_AGENT.formatted(agentDID));
		RequestContext agent = context(owner, agentDID);
		for (ACell token : ctx.getTokens()) agent = narrowedByToken(agent, RT.ensureMap(token));
		// The step goes on with the request that drives it, handed to the agent: the
		// agent's own run starts with it, and the owner's request hands over to it
		return ctx.actingAs(agent).withAgentId(agentId).withRoute(ctx.getRoute()).via(AGENT_ADAPTER, Maps.empty());
	}

	private static final AString AGENT_ADAPTER = Strings.intern(covia.adapter.AgentAdapter.NAME);

	/**
	 * The id of {@code principal} as one of {@code owner}'s agents, or null when
	 * it is not one. The owner comes from a record or a context, never from the
	 * principal's name: an agent-shaped DID names an agent of {@code owner} only
	 * when it is exactly {@code <owner>:g:<id>}.
	 */
	public static AString agentIdIn(AString owner, AString principal) {
		if (owner == null || principal == null) return null;
		AString agentId = covia.grid.Principals.agentIdOf(principal);
		return (agentId != null && principal.equals(covia.grid.Principals.agentDID(owner, agentId)))
			? agentId : null;
	}

	/**
	 * The context a request authenticated through {@code owner}'s channel
	 * binding runs under (COG-3 §7): its identified principal as it acts now
	 * ({@link #context(AString, AString)}), carrying the result's record without
	 * its {@code userDID}, and started at the binding: its route's first record
	 * is the binding's ({@link covia.adapter.messaging.ChannelAuthentication#step}),
	 * vouching for the principal the binding identified. The
	 * one place a request context gains an authentication record. That record
	 * is attribution, not evidence, so the context has no origin: a message a
	 * bot brings, and an operation the bot runs for it,
	 * are never the user in person ({@link #inPersonDenial}).
	 *
	 * @throws AuthException as {@link #context(AString, AString)}
	 */
	public RequestContext channelContext(AString owner, covia.venue.auth.AuthResult result) {
		AMap<AString, ACell> record = result.toData().dissoc(covia.venue.auth.AuthResult.USER_DID);
		AMap<AString, ACell> step = covia.adapter.messaging.ChannelAuthentication.step(record);
		return context(owner, result.userDID()).withAuthentication(record)
			.via(result.authentication().method(), step, covia.adapter.messaging.ChannelAuthentication.text(step));
	}

	/** Why the public principal cannot act: the operator has public access off. */
	public static final String PUBLIC_ACCESS_OFF = "Anonymous callers are not served: the venue's public access is off";

	/** Why a record cannot act as a principal: it is neither the owner nor one of the owner's agents. */
	public static final String FOREIGN_PRINCIPAL = "%s acts neither as %s nor as one of its agents";

	/** Why a step did not run: only the agent's own run, or its owner, may make an agent act. */
	public static final String NOT_AGENTS_STEP = "%s cannot run a step of agent %s: only the agent's own run or its owner can make it act";

	/** Why a step did not run: an access token or callable that is restricted, or no longer stands, narrows the request. */
	public static final String STEP_NARROWED = "%s cannot run a step of agent %s: an access token or callable narrows the request, "
		+ "and only a request with all of the authority it acts with can make an agent act";

	/** Why a step did not run: it names no agent that exists here. */
	public static final String NO_SUCH_AGENT = "%s is not an agent here";

	/** True when {@code resource} is the caller's own: a bare/relative/scheme path,
	 *  a resource-less check ({@code null}), or an explicit {@code did:<self>/…},
	 *  where self is the namespace the request acts in or the principal that
	 *  acts (an agent's own DID). A {@code did:<other>/…} path is another
	 *  principal's. Owner = the DID prefix before the first {@code /}, compared
	 *  by equality. */
	private static boolean ownedByCaller(RequestContext ctx, AString resource) {
		if (resource == null || ctx == null) return true;
		AString owner = ownerOf(resource);
		if (owner == null) return true;
		return owner.equals(ctx.getUserDID()) || owner.equals(ctx.getAuthorityDID());
	}

	/** The owner DID of a {@code did:<owner>/…} resource (prefix before the first
	 *  {@code /}), or null for a bare/relative resource. */
	public static AString ownerOf(AString resource) {
		if (resource == null) return null;
		String s = CapabilityChecker.canonicalResource(resource.toString(), null);
		if (!s.startsWith("did:")) return null;
		int slash = s.indexOf('/');
		return Strings.create(slash < 0 ? s : s.substring(0, slash));
	}

	/**
	 * The single authorisation seam. Does the request's authority cover
	 * {@code (resource, ability)}? One rule for every principal: its scope over
	 * its own namespaces, plus what it holds.
	 *
	 * <ul>
	 * <li>Its own namespaces are the one it acts in, its own DID's (an agent's),
	 * and resources this venue does not host (scheme and remote references).
	 * There a {@code null} scope is unrestricted, and any other scope covers
	 * what its grants cover.</li>
	 * <li>Another identity's resource that this venue hosts is reached only by
	 * what the request holds ({@link #crossUserAllows}: a presented proof, an
	 * agent's admission, the public scope), never by its scope, unrestricted or
	 * not. No caller need classify a resource before asking.</li>
	 * </ul>
	 *
	 * <p>Grants are additive: nothing subtracts. A use they cover must also
	 * satisfy the rules its resource's owner has placed on it
	 * ({@link #ruleDenial}), which bind every request but that owner's own
	 * direct one and grant nothing.</p>
	 */
	public boolean authorityCovers(RequestContext ctx, AString resource, AString ability) {
		return authorityCovers(ctx, resource, ability, null);
	}

	/**
	 * Whether the request's authority may cover {@code (resource, ability)}:
	 * as {@link #authorityCovers}, with each {@code nb.gate} caveat on the
	 * grants it relies on counted as passing. It answers a question asked before
	 * the invocation's input exists, which no gate can rule on yet, such as
	 * whether a reference resolves for this request; the use itself is checked
	 * with its gates run.
	 */
	public boolean authorityMayCover(RequestContext ctx, AString resource, AString ability) {
		return ctx != null && authorityCovers(ctx.withGatesPending(), resource, ability);
	}

	/** As above for a use that sends a value to {@code destination}: a grant's
	 *  {@code nb.url} caveat must cover it. */
	public boolean authorityCovers(RequestContext ctx, AString resource, AString ability, AString destination) {
		return grantsCover(ctx, resource, ability, destination)
			&& ruleDenial(ctx, resource, ability, destination) == null;
	}

	/**
	 * What {@link #authorityCovers} asks before the rules on the resource: do
	 * the request's grants, as what narrows it leaves them, cover the use?
	 */
	private boolean grantsCover(RequestContext ctx, AString resource, AString ability, AString destination) {
		if (ctx == null) return false;
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) return grantsCover(frame, ctx.inNamespace(resource), ability, destination);
		if (isAnothers(ctx, resource)) return crossUserAllows(ctx, resource, ability, destination) && narrowingsCover(ctx, resource, ability, destination);
		return scopeOrHeldCovers(ctx, resource, ability, destination);
	}

	/**
	 * Whether every access token narrowing the request covers
	 * {@code (resource, ability)}: what it holds beyond its scope (a proof, an
	 * admission, the public scope) reaches only as far as its tokens' caps do.
	 * True when no token narrows it.
	 */
	private boolean tokensCover(RequestContext ctx, AString resource, AString ability, AString destination) {
		for (ACell link : ctx.getTokens()) {
			AccessToken token = resolveToken(RT.ensureMap(link));
			if (token == null) return false;
			AVector<ACell> caps = token.caps().scope();
			if (caps != null && ctx.denialUnder(caps, resource, ability, token.owner(), destination) != null) return false;
		}
		return true;
	}

	/** Whether {@code resource} is another identity's that this venue hosts, and not in the namespace of an agent the request controls. */
	private boolean isAnothers(RequestContext ctx, AString resource) {
		return !ownedByCaller(ctx, resource) && isHosted(resource) && !controlsAgentAt(ctx, resource);
	}

	/**
	 * Whether the request's scope, or what it holds, covers
	 * {@code (resource, ability)}. A null scope covers everything, with no proof
	 * or public evaluation: the common case by far. An agent's scope is read as
	 * it stands now, once for this check.
	 */
	private boolean scopeOrHeldCovers(RequestContext ctx, AString resource, AString ability, AString destination) {
		AVector<ACell> scope = ctx.scopeFor(resource);
		if (scope == null) return true;
		if (crossUserAllows(ctx, resource, ability, destination) && narrowingsCover(ctx, resource, ability, destination)) return true;
		return ctx.denialUnder(scope, resource, ability, ctx.getUserDID(), destination) == null;
	}

	/**
	 * Throwing form of {@link #authorityCovers}: enforces the authority at a point
	 * of action, raising {@link covia.exception.AuthException} with an actionable
	 * message when the caller's authority does not cover the request.
	 */
	public void requireAuthority(RequestContext ctx, AString resource, AString ability) {
		requireAuthority(ctx, resource, ability, null);
	}

	/** As above for a use that sends a value to {@code destination}. */
	public void requireAuthority(RequestContext ctx, AString resource, AString ability, AString destination) {
		requireGrants(ctx, resource, ability, destination);
		requireRules(ctx, resource, ability, destination);
	}

	/** Throwing form of {@link #grantsCover}. */
	private void requireGrants(RequestContext ctx, AString resource, AString ability, AString destination) {
		requireStanding(ctx);
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) {
			requireGrants(frame, ctx.inNamespace(resource), ability, destination);
			return;
		}
		if (grantsCover(ctx, resource, ability, destination)) return;
		if (ctx != null && isAnothers(ctx, resource)) throw anothersDenial(ctx, resource, ability);
		throw scopeDenial(ctx, resource, ability, destination);
	}

	/** Why an agent's admission policy did not let a request ask it: the policy admits nothing the caller acts for. */
	public static final String ACCEPTS_NOT_ADMITTED = "the target's accepts policy does not admit this caller";

	/** Why an agent's admission policy did not let a request ask it: the policy admits the caller, but what narrows it does not cover asking. */
	public static final String ACCEPTS_BEYOND_CAPS = "the target's accepts policy admits this caller, but the caps narrowing it do not cover asking";

	/** The refusal of another principal's resource the request holds no rights to. */
	private covia.exception.AuthException anothersDenial(RequestContext ctx, AString resource, AString ability) {
		AVector<ACell> proofs = (ctx != null) ? ctx.getProofs() : null;
		return RequestContext.denied(ctx, "Access denied: " + ability + " on " + resource
			+ " — accessing another user's resource requires " + ability + " rights"
			+ ((proofs == null || proofs.isEmpty())
				? " (no proof presented)" : " (the presented proofs do not cover it)")
			+ (isTalkAbility(ability)
				? "; " + (acceptsAdmit(ctx, resource) ? ACCEPTS_BEYOND_CAPS : ACCEPTS_NOT_ADMITTED) : ""),
			resource, ability);
	}

	/**
	 * Requires that the request may run {@code operation}, the reference as the
	 * caller gave it. Choosing what to run is not access to the namespace that
	 * publishes it: the operation runs with the request's own authority, and
	 * reading its definition is checked when it is resolved. So the request's
	 * scope, or a grant it presents, must cover {@code invoke} on the reference,
	 * whoever publishes it.
	 *
	 * @throws covia.exception.AuthException when neither covers it
	 */
	public void requireInvoke(RequestContext ctx, AString operation) {
		requireStanding(ctx);
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) {
			// A reference, checked as given against the authority's scope.
			requireInvoke(frame, operation);
			return;
		}
		if (ctx != null && scopeOrHeldCovers(ctx, operation, Abilities.INVOKE, null)) return;
		throw scopeDenial(ctx, operation, Abilities.INVOKE, null);
	}

	/** The refusal of {@code (resource, ability)} that the request's scope does not cover. */
	private static covia.exception.AuthException scopeDenial(RequestContext ctx, AString resource, AString ability,
			AString destination) {
		String denial = (ctx != null && ctx.getCaps() != null) ? ctx.grantsDenial(resource, ability, destination) : null;
		return RequestContext.denied(ctx, denial != null ? denial
			: "Capability denied: requires " + (ability != null ? ability : "(any ability)")
				+ " on " + (resource != null ? resource : "(any)")
				+ (ctx == null || ctx.getAuthorityDID() == null ? " (authenticate to act as an identity)" : ""),
			resource, ability);
	}

	/**
	 * What every request must still have, even where it acts of right: an
	 * account that has not been deleted, and, for work in a job, the job's
	 * account as it was when the job began.
	 *
	 * @throws AuthException when the request's account is gone
	 */
	public void requireStanding(RequestContext ctx) {
		if (ctx != null && ctx.getJob() instanceof VenueJob job) job.requireAccount();
		if (ctx != null) venueState.users().requireNotDeleted(ctx.getUserDID());
		// An authority from another account acts only while that account stands too.
		RequestContext frame = authorityFrame(ctx);
		if (frame != ctx) venueState.users().requireNotDeleted(frame.getUserDID());
	}

	/**
	 * Whether the request is the venue acting directly as itself: the venue's
	 * own DID, not one of its agents, and not narrowed by an access token. No
	 * delegation makes another caller this.
	 */
	public boolean isDirectVenue(RequestContext ctx) {
		return ctx != null && getDIDString().equals(ctx.getAuthorityDID())
			&& ctx.getExecutionScope().agentId() == null && !ctx.isNarrowed();
	}

	/** Opening of every {@link #requireVenueAuthority} denial. */
	public static final String VENUE_AUTHORITY_DENIED = "Venue administration denied";

	/**
	 * Venue-administration gate. Administrative operations (user provisioning,
	 * adapter and module lifecycle) are the venue's, authorised by the rule for
	 * every resource ({@link #hasVenueAuthority}).
	 *
	 * @param ctx Request context
	 * @param resource Venue-relative resource segment (e.g. {@code "users"}, {@code "adapters"})
	 * @param ability Required ability
	 * @throws covia.exception.AuthException when the caller lacks the authority
	 */
	public void requireVenueAuthority(RequestContext ctx, String resource, AString ability) {
		if (hasVenueAuthority(ctx, resource, ability)) return;
		throw new covia.exception.AuthException(VENUE_AUTHORITY_DENIED + ": requires " + ability
			+ " on " + getDIDString() + "/" + resource + " from the venue (call as the venue, as one of "
			+ "its agents whose caps include it, or present a venue-issued delegation)");
	}

	/**
	 * Whether the request's authority covers {@code <venue DID>/<resource>} for
	 * {@code ability} ({@link #authorityCovers}): the venue itself; one of its
	 * agents within its caps, so an agent its owner made unrestricted holds all
	 * of it; or a request presenting a venue-rooted delegation. The check behind
	 * {@link #requireVenueAuthority}.
	 */
	public boolean hasVenueAuthority(RequestContext ctx, String resource, AString ability) {
		return authorityCovers(ctx, venuePathPrefix.append(resource), ability);
	}

	/**
	 * {@link String}-literal convenience overload of
	 * {@link #requireAuthority(RequestContext, AString, AString)} — mirrors
	 * {@link RequestContext#requireCapability(String, String)}; the conversion to
	 * {@link AString} happens here, not at the call site.
	 */
	public void requireAuthority(RequestContext ctx, String resource, String ability) {
		requireAuthority(ctx,
			resource != null ? Strings.create(resource) : null,
			ability != null ? Strings.create(ability) : null);
	}

	/**
	 * Outbound-target policy for a URL the venue dials that no caller vouches
	 * for (a did:web document a presented token names): the http adapter's SSRF
	 * guard with the operator's allow and block lists, so nothing can reach what
	 * a direct HTTP call could not (#234). Fails closed when the http adapter is
	 * absent, or when the JVM does not resolve names through
	 * {@link covia.adapter.GuardedResolver}. A target a caller chose goes through
	 * {@link #requireSafeUrl(RequestContext, String)}.
	 *
	 * @param url URL string to validate
	 * @throws InvalidInputException naming the rule when the URL is refused
	 * @throws ConfigurationException when the guard cannot be enforced
	 */
	public void requireSafeUrl(String url) {
		ssrfGuard().requireSafeUrl(url);
	}

	/**
	 * Outbound-target policy for every caller-chosen URL the venue dials (an MCP
	 * server, an A2A peer, a model endpoint): {@link #requireSafeUrl(String)},
	 * unless the caller may have the venue dial anywhere
	 * ({@link #outboundUnrestricted}).
	 *
	 * @param ctx The caller that chose the target
	 * @param url URL string to validate
	 * @throws InvalidInputException naming the rule when the URL is refused
	 * @throws ConfigurationException when the guard cannot be enforced
	 */
	public void requireSafeUrl(RequestContext ctx, String url) {
		outboundUrl(ctx, url);
	}

	/** Normalises a caller-chosen HTTP URL before the outbound guard. Adapters
	 * must use the returned URL for both credential checks and transport. */
	public String outboundUrl(RequestContext ctx, String url) {
		String normalized = covia.utils.HTTPURLs.normalize(url).toString();
		if (!outboundUnrestricted(ctx)) requireSafeUrl(normalized);
		return normalized;
	}

	/** Authorises one actual HTTP send, including library requests and redirect
	 * hops. Ordinary egress and venue address policy are independent checks.
	 * Use the harness context for harness work, never the agent's tool context. */
	public void requireOutboundHttp(RequestContext ctx, String method, String url) {
		requireOutboundHttp(ctx, method, url, null);
	}

	/**
	 * {@link #requireOutboundHttp(RequestContext, String, String)} for a send by
	 * an adapter that talks to an endpoint its operator configured:
	 * {@code configured} is that endpoint's URL, or null for none. A send to
	 * that endpoint's origin needs the caller's outbound authority like any
	 * other, but passes the address policy, since the operator chose the target,
	 * as with {@code convex.peer}. A send anywhere else, such as to a media URL
	 * a platform returned, is checked in full, and so is the same address named
	 * by a caller, which never comes through here.
	 */
	public void requireOutboundHttp(RequestContext ctx, String method, String url, String configured) {
		AString ability = switch (method) {
			case "GET" -> Abilities.OUTBOUND_HTTP_GET;
			case "POST" -> Abilities.OUTBOUND_HTTP_POST;
			case "PUT" -> Abilities.OUTBOUND_HTTP_PUT;
			case "PATCH" -> Abilities.OUTBOUND_HTTP_PATCH;
			case "DELETE" -> Abilities.OUTBOUND_HTTP_DELETE;
			case "HEAD" -> Abilities.OUTBOUND_HTTP_HEAD;
			case "OPTIONS" -> Abilities.OUTBOUND_HTTP_OPTIONS;
			default -> throw new covia.exception.UnsupportedException(OUTBOUND_METHOD_UNSUPPORTED + method);
		};
		requireOutbound(ctx, ability, url, configured);
	}

	/**
	 * Authorises opening a WebSocket to an address the caller chose, or sending
	 * on one open to it: {@link Abilities#OUTBOUND_WEBSOCKET} on the caller's
	 * {@code outbound}, whose {@code nb.url} is a {@code wss} address, and the
	 * address policy.
	 *
	 * @return the address to connect to
	 * @throws InvalidInputException when the address is malformed or refused by the address policy
	 * @throws covia.exception.AuthException when the caller's authority does not cover it
	 */
	public java.net.URI requireOutboundSocket(RequestContext ctx, String url) {
		java.net.URI uri = covia.utils.HTTPURLs.normalizeSocket(url);
		requireOutbound(ctx, Abilities.OUTBOUND_WEBSOCKET, uri.toString(), null);
		return uri;
	}

	private void requireOutbound(RequestContext ctx, AString ability, String url, String configured) {
		// Protocol clients can legitimately encode separators in resource ids.
		// Check the exact transmitted URL; address policy needs only its origin.
		java.net.URI destination;
		try { destination = java.net.URI.create(covia.utils.HTTPURLs.httpForm(url)); }
		catch (IllegalArgumentException e) { throw new InvalidInputException(covia.utils.HTTPURLs.INVALID_URL); }
		String origin = covia.utils.HTTPURLs.normalize(destination.getScheme() + "://" + destination.getRawAuthority() + "/").toString();
		try {
			requireAuthority(ctx, Abilities.OUTBOUND, ability, Strings.create(url));
		} catch (covia.exception.AuthException e) {
			// Transports may place resolved credentials in a path or query. Keep
			// the missing capability, never echo the credential-bearing target.
			String reason = e.getMessage().replace(url, OUTBOUND_DESTINATION);
			if (e instanceof covia.exception.CapabilityDeniedException denied) {
				throw new covia.exception.CapabilityDeniedException(reason, denied.getResource(), denied.getAbility(), denied.getAuthority());
			}
			throw new covia.exception.AuthException(reason);
		}
		if (!outboundUnrestricted(ctx) && !origin.equals(configuredOrigin(configured))) requireSafeUrl(origin);
	}

	/** The origin of an operator-configured endpoint as the address policy compares it, or null for none or an unreadable URL, which is trusted for nothing. */
	private static String configuredOrigin(String configured) {
		if (configured == null) return null;
		try {
			java.net.URI endpoint = java.net.URI.create(configured);
			return covia.utils.HTTPURLs.normalize(endpoint.getScheme() + "://" + endpoint.getRawAuthority() + "/").toString();
		} catch (IllegalArgumentException | covia.exception.CoviaException e) {
			return null;
		}
	}

	public static final String OUTBOUND_DESTINATION = "the outbound destination";
	public static final String OUTBOUND_METHOD_UNSUPPORTED = "Unsupported outbound HTTP method: ";

	/**
	 * {@link #requireSafeUrl(RequestContext, String)} for a caller-chosen target
	 * that is a host rather than a URL (a Convex peer): the same guard and lists,
	 * without the scheme.
	 *
	 * @param ctx The caller that chose the target
	 * @param host Host name or address literal
	 * @throws InvalidInputException naming the rule when the host is refused
	 * @throws ConfigurationException when the guard cannot be enforced
	 */
	public void requireSafeHost(RequestContext ctx, String host) {
		if (!outboundUnrestricted(ctx)) ssrfGuard().requireSafeHost(host);
	}

	/** Venue-relative resource on which {@link Abilities#ADMIN_OUTBOUND_BYPASS} is delegated. */
	public static final String OUTBOUND = "outbound";

	/**
	 * Whether the caller may have the venue dial any target, unchecked by the
	 * outbound guard: whoever has venue authority for
	 * {@link Abilities#ADMIN_OUTBOUND_BYPASS} on {@code <venue DID>/outbound}, which an
	 * unrestricted agent of the venue's has. Every other caller is checked.
	 */
	public boolean outboundUnrestricted(RequestContext ctx) {
		return hasVenueAuthority(ctx, OUTBOUND, Abilities.ADMIN_OUTBOUND_BYPASS);
	}

	/** Opening of the refusal for a venue reached by a transport the outbound guard cannot check. */
	public static final String UNGUARDED_VENUE_TRANSPORT = "Venue transport cannot be checked by the outbound guard: ";

	/**
	 * Connects to a venue this venue dials on a caller's behalf — a grid or
	 * remote-agent target, an orchestration step's venue, the publisher of a
	 * remote asset reference. Whatever spelled the target (a URL or a DID), the
	 * address the connection will dial passes {@link #requireSafeUrl(String)}
	 * before any request is made. Other transports are refused. Each actual
	 * send checks ordinary outbound authority and current address policy.
	 *
	 * @param ctx The caller that chose the target
	 * @param spec Venue URL or DID
	 * @param auth Authentication the connection presents
	 * @return The connected venue, not yet contacted
	 * @throws IllegalArgumentException when the spec is malformed
	 * @throws InvalidInputException when its address is refused or its transport cannot be checked
	 * @throws ConfigurationException when the guard cannot be enforced
	 */
	public Venue connectVenue(RequestContext ctx, String spec, VenueAuth auth) {
		return connectVenue(ctx, spec, null, auth);
	}

	/**
	 * {@link #connectVenue(RequestContext, String, VenueAuth)} for a caller whose
	 * authority may have been reconstructed from a recovered job, to a venue
	 * whose DID may already be known. Every send checks current authority.
	 *
	 * @param venueDID The target's DID, as the hop proved it; credentials the
	 *        connection signs are audienced to it. Null when none is signed.
	 */
	public Venue connectVenue(RequestContext ctx, String spec, String venueDID, VenueAuth auth) {
		Venue venue = Grid.connect(spec, venueDID, auth);
		if (!(venue instanceof VenueHTTP http)) {
			throw new InvalidInputException(UNGUARDED_VENUE_TRANSPORT + spec);
		}
		outboundUrl(ctx, http.getBaseURI().toString());
		http.setRequestAuthorizer(request -> requireOutboundHttp(ctx, request.method(), request.uri().toString()));
		return venue;
	}

	private final covia.venue.auth.VenueProofs venueProofs;

	/**
	 * Why a credential audienced to {@code did} may not be sent to the venue
	 * reached at {@code target}, or null when it may: the venue there is
	 * proven to hold {@code did} by one of the operator's proof mechanisms,
	 * tried in order ({@code auth.venueProof}). A mechanism dials the target
	 * only through {@link #connectVenue}, so the outbound guard applies unless
	 * the caller may have the venue dial anywhere. With
	 * {@code auth.requireVenueProof} off, every target may.
	 *
	 * @param ctx The caller that chose the target
	 * @param target Venue URL or DID
	 * @param did The DID the credential is audienced to
	 * @return null, or every mechanism's reason for not proving {@code did}
	 */
	public String venueProof(RequestContext ctx, String target, String did) {
		if (!config().isRequireVenueProof()) return null;
		return venueProofs.prove(target, did, () -> connectVenue(ctx, target, null, VenueAuth.none()));
	}

	private HTTPAdapter ssrfGuard() {
		if (!(getAdapter("http") instanceof HTTPAdapter http)) {
			throw new ConfigurationException("SSRF validation unavailable: http adapter not registered");
		}
		return http;
	}

	// ========== Secret resolution ==========

	/** Whether a value is a reference into a secret store rather than a literal:
	 *  {@code s/NAME} or {@code /s/NAME} (the caller's own), or {@code <did>/s/NAME}
	 *  (another principal's, usable under a {@code secret/use} grant), its DID
	 *  perhaps in short form ({@code u:bob/s/NAME}), which resolving it expands. */
	public static boolean isSecretRef(String value) {
		if (value == null) return false;
		if (CapabilityChecker.isShortForm(value)) return value.contains("/s/");
		String name = CapabilityChecker.canonicalResource(value, null);
		return name.startsWith("s/") || (name.startsWith("did:") && name.contains("/s/"));
	}

	/** The secret name a reference points at: {@code s/} or {@code /s/} stripped, a bare name unchanged. */
	public static String secretName(String secretRef) {
		String name = CapabilityChecker.canonicalResource(secretRef, null);
		return name.startsWith("s/") ? name.substring(2) : name;
	}

	/**
	 * Resolves a secret reference for use, under the caller's authority.
	 *
	 * <p>Using a secret is an action on {@code <owner>/s/NAME} requiring
	 * {@link Abilities#SECRET_USE}, checked here and nowhere else, whoever named
	 * it: the caller in its input, or an operation in its metadata. The owner's
	 * own secrets ({@code s/NAME}, {@code /s/NAME} or a bare {@code NAME}) are
	 * covered as the rest of its namespace is: of right for the owner, and for
	 * an agent as far as its caps reach (UCAN.md §5.4). Anyone else's, named
	 * {@code <did>/s/NAME}, needs a presented proof, or the public scope for the
	 * public store, whose operator-provisioned secrets are nobody's own. A grant
	 * may be bound to a destination with {@code nb.url}; {@link #resolveSecret(String,
	 * RequestContext, String)} is the form adapters use when they know where the
	 * value is going, and a use with no destination never satisfies such a
	 * caveat. An operation that uses a secret under its owner's authority, such
	 * as a credential an operator configured, resolves it with that owner's
	 * context. The venue's own secrets are its configured store and its process
	 * environment. There is no fallback of any kind.</p>
	 *
	 * @param secretRef Secret name, {@code s/NAME} or {@code <did>/s/NAME}
	 * @param ctx Request context (identity and authority)
	 * @return Decrypted plaintext, or null when the store holds no such secret
	 * @throws covia.exception.AuthException when the caller's authority does not cover the use
	 * @throws IntegrityException with {@link #SECRET_INTEGRITY} when the store holds the secret
	 * but it failed its integrity check, with the store's report as its cause
	 */
	public String resolveSecret(String secretRef, RequestContext ctx) {
		return resolveSecret(secretRef, ctx, null);
	}

	/**
	 * As {@link #resolveSecret(String, RequestContext)} for a value that is
	 * about to be sent to {@code destination}, an outbound url the adapter can
	 * vouch for: a {@code secret/use} grant bound to a url prefix covers the use
	 * only when the destination falls under it.
	 */
	public String resolveSecret(String given, RequestContext ctx, String destination) {
		if (given == null || ctx == null || ctx.getUserDID() == null) return null;
		String secretRef = expandPath(Strings.create(given)).toString();
		AString owner = secretOwner(secretRef, ctx.getUserDID());
		if (owner == null) return null;
		AString named = ownerOf(Strings.create(secretRef));
		String name = (named == null) ? secretName(secretRef)
			: CapabilityChecker.canonicalResource(secretRef, null).substring(named.toString().length() + 3);
		if (name.isEmpty() || name.indexOf('/') >= 0) return null;   // one secret name, as secret:set requires
		requireLocalAccess(ctx, Strings.create(owner + "/s/" + name), Abilities.SECRET_USE,
			destination != null ? Strings.create(destination) : null);
		return decryptSecret(owner, name);
	}

	/**
	 * Whether {@code secretRef} names a secret in the caller's own store, the
	 * caller being the store's user or one of its agents. False for another
	 * principal's store, the public store and a malformed reference. An
	 * operation whose result would leave the caller holding material derived
	 * from a secret accepts only the caller's own: a {@code secret/use} grant
	 * is use without seeing the value, never possession. Using the secret is
	 * still checked where it is resolved.
	 */
	public boolean isOwnSecretRef(String secretRef, RequestContext ctx) {
		if (secretRef == null || ctx == null || ctx.getUserDID() == null) return false;
		AString owner = secretOwner(expandPath(Strings.create(secretRef)).toString(), ctx.getUserDID());
		return owner != null && isOwnSecret(owner, authorityFrame(ctx));
	}

	/**
	 * Whether {@code secretRef} names a secret the operator provisions: one in
	 * the venue's own store (its configured secrets and process environment)
	 * or the public principal's. A credential from there that a remote service
	 * refuses is the operator's to fix, not the caller's.
	 */
	public boolean isOperatorSecretRef(String secretRef, RequestContext ctx) {
		if (secretRef == null || ctx == null || ctx.getUserDID() == null) return false;
		AString owner = secretOwner(expandPath(Strings.create(secretRef)).toString(), ctx.getUserDID());
		return owner != null && (isVenuePrincipal(owner) || isPublicPrincipal(owner));
	}

	/** The DID whose store {@code secretRef} names: {@code caller} for the own
	 *  forms, the whole DID of {@code <did>/s/NAME}; null when malformed. */
	private static AString secretOwner(String secretRef, AString caller) {
		AString owner = ownerOf(Strings.create(secretRef));
		if (owner == null) return caller;
		// <did>/s/NAME: the owner is the whole DID, never a path under one.
		return CapabilityChecker.canonicalResource(secretRef, null).startsWith("/s/", owner.toString().length()) ? owner : null;
	}

	/** Whether {@code owner}'s store is the caller's own: the caller is the user
	 *  or one of its agents, a delegate acting as the user under
	 *  {@code admin/sudo} included. Work such a delegate left before that was a
	 *  call into the user is in the user's namespace but is neither. The public
	 *  principal's store is provisioned by the operator and nobody's own. */
	private boolean isOwnSecret(AString owner, RequestContext ctx) {
		if (!owner.equals(ctx.getUserDID()) || isPublicPrincipal(owner)) return false;
		// By the caller, not the namespace: earlier delegate work is in the user's namespace too.
		AString caller = ctx.getAuthorityDID();
		return owner.equals(caller) || agentIdIn(owner, caller) != null;
	}

	/** Refusal for a stored secret that failed its integrity check; the secret's name follows. */
	public static final String SECRET_INTEGRITY = "Secret failed its integrity check, so it cannot be used. The venue "
		+ "operator has been told; its owner can set it again with secret:set: ";

	/** One user's secret of one name, decrypted; null when the user or the secret
	 *  is absent. The venue's own secrets also come from its process environment. */
	private String decryptSecret(AString userDID, String name) {
		User user = venueState.users().user(userDID);
		if (user == null) return isVenuePrincipal(userDID) ? environmentSecret(name) : null;
		AString value;
		try {
			value = user.secrets().decrypt(Strings.create(name), SecretStore.keys(keyPair));
		} catch (IntegrityException e) {
			// A secret that fails its integrity check is NOT the same as "secret not
			// set". Collapsing both to null masked #91-class identity/key
			// misconfigurations as absence. Logged here for the operator, as a
			// misconfigured venue key is theirs to fix; values are never logged.
			throw IntegrityException.found(SECRET_INTEGRITY + name, userDID, e);
		}
		if (value != null) return value.toString();
		return isVenuePrincipal(userDID) ? environmentSecret(name) : null;   // null == genuinely absent
	}

	/** The venue process environment as the venue principal's second secret source. */
	private static String environmentSecret(String name) {
		String value = System.getenv(name);
		return (value == null || value.isBlank()) ? null : value;
	}

	/**
	 * Provisions secrets declared in the venue config into the appropriate
	 * per-user encrypted secret stores.
	 *
	 * <p>Reads {@link Config#SECRETS} ({@code {<userKey>: {<name>: <value>}}}).
	 * Top-level keys resolve as follows:</p>
	 * <ul>
	 *   <li>{@code "venue"} — the venue's own DID (see {@link #getDIDString})</li>
	 *   <li>{@code "public"} — {@code <venueDID>:public}, the anonymous user</li>
	 *   <li>Anything else — a DID, or a user of this venue in short form
	 *   ({@link #expandPrincipal}); one that names no principal here is
	 *   skipped with a warning</li>
	 * </ul>
	 *
	 * <p>Each named secret overwrites any existing value under that name for
	 * that user. Names not listed in config are left untouched. Per-secret
	 * failures are logged at warn but do not fail venue startup.</p>
	 *
	 * <p>Values themselves are never logged.</p>
	 *
	 * @return number of secrets successfully provisioned (0 if none configured)
	 */
	@SuppressWarnings("unchecked")
	public int provisionConfiguredSecrets() {
		AMap<AString, ACell> secrets = config.getSecrets();
		if (secrets == null || secrets.isEmpty()) return 0;

		AString venueDID = getDIDString();
		AString publicDID = Strings.create(venueDID.toString() + ":public");
		SecretStore.Keys secretKeys = SecretStore.keys(keyPair);

		int total = 0;
		for (long i = 0; i < secrets.count(); i++) {
			java.util.Map.Entry<AString, ACell> entry = secrets.entryAt(i);
			AString userKey = entry.getKey();
			ACell rawNames = entry.getValue();
			if (!(rawNames instanceof AMap)) {
				log.warn("Configured secrets for '{}' must be a map; ignoring", userKey);
				continue;
			}

			AString targetDID;
			String userKeyStr = userKey.toString();
			User user;
			try {
				targetDID = switch (userKeyStr) {
					case "venue" -> venueDID;
					case "public" -> publicDID;
					default -> expandPrincipal(userKey);
				};
				user = venueState.users().ensure(targetDID);
			} catch (Exception e) {
				log.warn("Could not resolve user '{}' for configured secrets: {}",
					userKeyStr, e.getMessage());
				continue;
			}

			AMap<AString, ACell> nameMap = (AMap<AString, ACell>) rawNames;
			int provisioned = 0;
			for (long j = 0; j < nameMap.count(); j++) {
				java.util.Map.Entry<AString, ACell> nv = nameMap.entryAt(j);
				AString name = nv.getKey();
				AString value = RT.ensureString(nv.getValue());
				if (value == null) {
					log.warn("Configured secret '{}' for user '{}' has non-string value; skipping",
						name, userKeyStr);
					continue;
				}
				try {
					user.secrets().store(name, value, secretKeys);
					provisioned++;
				} catch (Exception e) {
					log.warn("Failed to provision secret '{}' for user '{}': {}",
						name, userKeyStr, e.getMessage());
				}
			}
			if (provisioned > 0) {
				log.info("Provisioned {} secret(s) for {} ({})",
					provisioned, userKeyStr, targetDID);
			}
			total += provisioned;
		}
		return total;
	}

}
