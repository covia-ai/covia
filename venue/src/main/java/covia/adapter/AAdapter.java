package covia.adapter;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.util.ThreadUtils;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.Path;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.core.util.SoftCache;
import convex.lattice.cursor.AForkableCursor;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.CoviaException;
import covia.exception.FaultException;
import covia.exception.JobFailedException;
import covia.exception.UnavailableException;
import covia.grid.Assets;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.AdapterState;
import covia.venue.RequestContext;

public abstract class AAdapter {
	public static final String LATTICE_READ_ONLY = "Adapter lattice view is read-only";

	/**
	 * Opt-in, user-visible lattice at x/adapterName: {@code owner}'s, for request
	 * {@code ctx}, whose authority over it the router has checked. Return a
	 * connected cursor or a pure projected snapshot, or null to expose nothing.
	 * Resolution must be local and side-effect-free; never return the entire
	 * private adapter state unless every field is intentionally visible to this
	 * user. Select state by {@code owner}, never by the request's namespace or
	 * execution, which are its own, and retain account lifecycle guards.
	 * Views live for one operation/transaction and must not be cached.
	 * The default is no route; exposed views are read-only unless opted in below.
	 */
	public AForkableCursor<ACell> latticeView(AString owner, RequestContext ctx) {
		return null;
	}

	/**
	 * Additional write/delete policy for a path relative to this adapter's view:
	 * {@code path} is the stretch of the caller's path below the view root.
	 * Ordinary CRUD capabilities are enforced by the router as well. Keep this
	 * pure: it can run again during an atomic update. Writable views must commit
	 * to their authoritative lattice state, not to a disposable snapshot. Return
	 * null to allow, or a refusal reason that reaches the caller unchanged. The
	 * adapter also owns value validation in its cursor write transformation.
	 * {@code owner} and {@code ctx} are as for {@link #latticeView}.
	 */
	public String latticeWriteDenial(AString owner, RequestContext ctx, Path path) {
		return LATTICE_READ_ONLY;
	}

	private static final Logger log=LoggerFactory.getLogger(AAdapter.class);
	protected static final int MAX_FAILURE_CHARS = 1024;

	/**
	 * Virtual thread executor for IO-bound blocking operations.
	 * Adapters should use this instead of the default ForkJoinPool.
	 */
	public static final ExecutorService VIRTUAL_EXECUTOR = ThreadUtils.getVirtualExecutor();

	public Engine engine;
	private AdapterState adapterState;
	/** Explicit public operation declarations, independent of mutable catalogue bindings. */
	private AMap<AString, AMap<AString, ACell>> operations = Maps.empty();
	public static final String INVALID_OPERATION_NAME = "Operation name must not be blank";
	public static final String INVALID_OPERATION_METADATA = "Published operation metadata must contain an operation map";
	public static final String DUPLICATE_OPERATION_NAME = "Conflicting operation declaration: ";

	/**
	 * Applies this adapter's <em>effective adapter configuration</em> — the
	 * venue's {@code adapters.<name>} block, overlaid by any runtime
	 * reconfiguration ({@code v/ops/venue/adapter/configure}). Called by
	 * {@link Engine#registerAdapter} before {@link #install(Engine)}, and again
	 * whenever the configuration changes while the adapter is live.
	 *
	 * <p>Adapters that read their config lazily via
	 * {@link Engine#adapterConfig(String)} at each call need not override this
	 * — they see new settings automatically. Override to validate settings up
	 * front or to rebuild cached derived state (clients, connection pools,
	 * allow-lists). Returning accepts the configuration. To object, throw: a
	 * setting the adapter refuses is a
	 * {@link covia.exception.ConfigurationException} with an actionable
	 * message, whoever supplied the settings. A refused reconfiguration is
	 * reverted to the previous settings; a refused configuration at
	 * registration or enable leaves the adapter failed. Any other exception
	 * that escapes and is not a Covia exception is this adapter's fault
	 * (docs/ERRORS.md). An adapter from a venue module is configured the same
	 * way.</p>
	 *
	 * @param config effective adapter configuration, empty when none
	 * @param strict whether venue {@code strictConfig} is enabled
	 */
	public void configure(AMap<AString, ACell> config, boolean strict) {
	}

	/**
	 * Adapter-owned introspection, merged into this adapter's
	 * {@code v/info/adapters/<name>} record — the one place an adapter tells
	 * agents and clients facts about itself that are not operations: where
	 * its protocol is mounted, which optional feature is on, what a client
	 * needs to know to connect. Published when the adapter is materialised and
	 * again after every {@link #configure} so it reflects the effective
	 * configuration; keep it to facts that hold until the next reconfigure —
	 * live state (counts, connections, sessions) belongs in an operation or
	 * an explicit {@link #latticeView(AString, RequestContext)}.
	 *
	 * <p>The framework keys {@code name}, {@code description}, {@code kernel},
	 * {@code module} and {@code operations} are reserved and win over anything
	 * returned here.</p>
	 *
	 * @return extra fields for the adapter's info record, or null for none
	 */
	public AMap<AString, ACell> info() {
		return null;
	}

	// ========== The adapter as a principal ==========

	/** Separates the venue's DID from an adapter's name in the adapter's principal, as {@code x/} does in its path. */
	public static final String PRINCIPAL_SEP = ":x:";
	/** One segment of an adapter principal's path: one word a DID keeps as it is. */
	private static final java.util.regex.Pattern SEGMENT = java.util.regex.Pattern.compile("[A-Za-z0-9._-]{1,64}");
	/** The segment that would make a principal read as an agent's ({@link covia.grid.Principals#AGENT_SEP}). */
	private static final String AGENT_SEGMENT = "g";
	/** Why an adapter cannot be a principal: its name, which is not one segment in the shape a DID keeps. */
	public static final String INVALID_ADAPTER_NAME = "Adapter %s cannot be a principal: its name must be letters, digits, "
		+ "'.', '_' or '-', and not 'g'";
	/** Why a sub-principal cannot be made: the path, then the adapter. */
	public static final String INVALID_SUB_PRINCIPAL = "Sub-principal path '%s' of adapter %s must be one or more segments "
		+ "of letters, digits, '.', '_' or '-', separated by '/', none of them 'g'";

	/**
	 * This adapter as a principal, {@code <venueDID>:x:<name>}, as
	 * {@code x/<name>} is its path: who a message comes from when the adapter
	 * itself is its source ({@link #sourceContext}). A reader is told it as
	 * {@code adapter x/<name>} (AUTHORITY.md, Provenance). It holds no
	 * authority ({@link Engine#context(AString)}): it says who a message is
	 * from, nothing more.
	 *
	 * @throws IllegalStateException with {@link #INVALID_ADAPTER_NAME} when the adapter's name is not one such segment
	 */
	public final AString principal() {
		String name = getName();
		if (!segmentsValid(new String[] {name})) throw new IllegalStateException(INVALID_ADAPTER_NAME.formatted(name));
		return Strings.create(engine.getDIDString() + PRINCIPAL_SEP + name);
	}

	/**
	 * A sub-principal of this adapter at {@code path} below it, such as one
	 * room of an adapter that keeps rooms: {@code <venueDID>:x:<name>:<segment>…},
	 * told to a reader as {@code adapter x/<name>/<path>}. Each segment of
	 * {@code path} is one word of letters, digits, {@code . _ -}, and segments
	 * are separated by {@code /}. Like the adapter's own principal, it holds no
	 * authority.
	 *
	 * @throws IllegalArgumentException with {@link #INVALID_SUB_PRINCIPAL} for a path in any other shape
	 */
	public final AString principal(String path) {
		String[] segments = (path == null) ? new String[0] : path.split("/", -1);
		if (segments.length == 0 || !segmentsValid(segments)) {
			throw new IllegalArgumentException(INVALID_SUB_PRINCIPAL.formatted(path, getName()));
		}
		return Strings.create(principal() + ":" + String.join(":", segments));
	}

	/**
	 * The path {@code principal} names when it is an adapter's principal, or
	 * one of its sub-principals, of {@code engine}'s venue: {@code x/<name>} or
	 * {@code x/<name>/<path>}; otherwise null. Read from the DID's shape alone,
	 * so it names an adapter that is not loaded as well.
	 */
	public static String path(Engine engine, AString principal) {
		if (engine == null || principal == null) return null;
		String did = principal.toString();
		for (int i = did.indexOf(PRINCIPAL_SEP); i > 0; i = did.indexOf(PRINCIPAL_SEP, i + 1)) {
			if (!engine.isVenuePrincipal(Strings.create(did.substring(0, i)))) continue;
			String[] segments = did.substring(i + PRINCIPAL_SEP.length()).split(":", -1);
			return segmentsValid(segments) ? "x/" + String.join("/", segments) : null;
		}
		return null;
	}

	private static boolean segmentsValid(String[] segments) {
		for (String segment : segments) {
			if (!SEGMENT.matcher(segment).matches() || AGENT_SEGMENT.equals(segment)) return false;
		}
		return true;
	}

	/**
	 * A context whose principal is this adapter, or its sub-principal at
	 * {@code path} when that is not null: where a message the adapter itself
	 * is the source of comes from, such as a notification it delivers to a
	 * session that asked for it
	 * ({@link AgentAdapter#deliverSessionMessage(RequestContext, AString, AString, convex.core.data.Blob, ACell)}).
	 * Its route is one record by this adapter vouching for that principal,
	 * with {@code fields} and {@code text} ({@link RequestContext#via}), and
	 * reads as {@code adapter x/<name>/<path> (<text>)}. It holds no authority.
	 *
	 * @param path the sub-principal's path below this adapter, or null for the adapter itself
	 * @param fields the adapter's record of the message's source, or null for none
	 * @param text what a reader is told of it ({@link #routeText}), or null for nothing more
	 * @throws IllegalArgumentException as {@link #principal(String)}
	 */
	public RequestContext sourceContext(String path, AMap<AString, ACell> fields, covia.venue.RouteText text) {
		AString principal = (path == null) ? principal() : principal(path);
		return engine.context(principal).via(Strings.create(getName()), (fields == null) ? Maps.empty() : fields, text);
	}

	/**
	 * This adapter's wording for one of its route records, shown to
	 * {@code reader} after the part the venue writes, which names the
	 * principal the record vouches for and this adapter (AUTHORITY.md,
	 * Provenance). The venue calls it each time it shows the record. The
	 * default, null, shows the text stored with the record
	 * ({@link RequestContext#via}). Override it to word a record for its
	 * reader or its context: name a principal as the reader would with
	 * {@link covia.venue.Provenance.Reader#name}, or with a {@code who} part,
	 * and give values from the record as typed parts, whose shape the venue
	 * checks as it shows them. The answer must depend on the record and the
	 * reader alone, so a record reads the same every time. While this adapter
	 * is not loaded, or when this throws, the stored text shows instead.
	 *
	 * @param record the stored route record, {@code via} naming this adapter
	 * @param reader whom the text is for
	 * @return the wording to show, or null for the stored text
	 */
	public covia.venue.RouteText routeText(AMap<AString, ACell> record, covia.venue.Provenance.Reader reader) {
		return null;
	}

	/**
	 * Index of assets installed by this adapter.
	 * Maps asset Hash to asset metadata (AString).
	 */
	@SuppressWarnings("unchecked")
	protected Index<Hash, AString> installedAssets = (Index<Hash, AString>) Index.EMPTY;

	/**
	 * Binds this adapter to the engine and its state and declares its assets
	 * and catalogue ({@link #installAssets()}), in memory: the venue writes
	 * them when it publishes the registration. Starts nothing.
	 *
	 * @param engine The engine this adapter is installed in
	 */
	public void install(Engine engine) {
		this.engine=engine;
		this.adapterState=engine.adapterState(getName());
		installAssets();
	}

	/**
	 * Starts adapter-owned inbound/background workers after venue assembly and
	 * recovery: the instance has become the venue's live one. Installation must
	 * only bind state and declare assets; workers that can invoke operations
	 * belong here. Runtime registration and enable call this after publication
	 * on an already-started engine, and so do a restart and a failed
	 * replacement that restores this instance. Implementations must be
	 * idempotent because enable may retain an installed instance.
	 *
	 * <p>A failure here is this adapter's alone: the engine calls {@link #stop()}
	 * to end whatever it started, and the adapter stays enabled but not running,
	 * its operations refused, until a restart starts it
	 * ({@link Engine#restartAdapter}). Throw a {@link covia.exception.CoviaException}
	 * with a reason an operator can act on, such as an
	 * {@link covia.exception.UnavailableException} for a port in use or a
	 * service out of reach; anything else is reported as a fault.</p>
	 *
	 * <p>Constructors, configuration and {@link #install(Engine)} are inert: they
	 * start no thread, process, network activity or operator code, and a
	 * {@code configure} call starts work only while this adapter is started, as
	 * its own state records, not because it has an engine. During {@link Engine#launch(java.util.function.Function)},
	 * this hook runs only after application setup, catalogue publication, secret
	 * provisioning and recovery. Recovering a Job may itself execute work before
	 * this hook, so recovery prerequisites must be established during installation
	 * or the application's pre-start hook. Implement {@link AutoCloseable} to
	 * release workers/resources on replacement, unload, shutdown or failed
	 * startup; close must be idempotent and tolerate partial installation/activation.
	 * Do not block here waiting for another adapter's workers or the HTTP listener.</p>
	 *
	 * <p>The engine calls this and {@link #stop()} under its monitor, after the
	 * registry change they announce, never from a lattice transaction or on a
	 * fork of the venue's state.</p>
	 */
	public void start() {
		// Most adapters have no autonomous workers.
	}

	/**
	 * Stops the workers {@link #start()} started, keeping the instance and its
	 * resources: it was disabled, is being replaced or restarted, or its start
	 * failed. {@link #start()} follows when it is enabled again, restarted, or a
	 * failed replacement restores it. Called only on a started engine. When it
	 * returns the adapter starts no further autonomous work, and work in progress
	 * neither commits nor acts outside the venue, so a replacement starts with no
	 * predecessor running beside it. Implementations must be idempotent; closing
	 * the adapter also ends its workers, with or without this.
	 */
	public void stop() {
		// Most adapters have no autonomous workers.
	}

	public static final String NO_STATE_MIGRATION = "Adapter '%s' has no state migration from version %d";

	/**
	 * The steps of the private state schema this adapter reads and writes at
	 * {@code :adapters/<name>}, in order: step {@code i} takes state at version
	 * {@code i} to version {@code i + 1}. None, the default, means the adapter
	 * does not version its state. When the stored shape changes, add a step at
	 * the end; a released step never changes. Each step is a
	 * {@link covia.venue.migration.MigrationStep}, and cannot depend on this
	 * adapter's configuration.
	 *
	 * <p>Steps run in order from the recorded version, enabled or disabled,
	 * before {@link #configure}, install and any deletion hook. A built-in or
	 * configured-module adapter migrates at launch, after the venue's own steps,
	 * in the one transaction that opens the venue; an adapter registered later
	 * migrates in its own transaction as it registers. The new version is
	 * recorded with the steps. A venue holding no state for this adapter records
	 * its version, lower or higher, without running them.</p>
	 */
	public java.util.List<covia.venue.migration.MigrationStep> stateSteps() {
		return java.util.List.of();
	}

	/**
	 * Version of this adapter's state schema: the number of
	 * {@link #stateSteps()}. The venue records the version each adapter's state
	 * has reached, so a step runs once per venue. Stored state recorded at a
	 * version above this one is refused with a
	 * {@link covia.venue.UnsupportedVersionException}. Overriding it, with
	 * {@link #migrateState}, is the deprecated form of {@link #stateSteps()}.
	 */
	public long stateVersion() {
		return stateSteps().size();
	}

	/**
	 * Migrates this adapter's state from {@code version} to {@code version + 1}
	 * by running that step of {@link #stateSteps()}.
	 *
	 * @param version the version {@code state} is at, below {@link #stateVersion()}
	 * @param state this adapter's state at that version, never null
	 * @return the state at {@code version + 1}
	 * @deprecated Give the steps as {@link #stateSteps()}, and do not override
	 *             {@link #stateVersion()}.
	 */
	@Deprecated(since = "0.11.0", forRemoval = true)
	public ACell migrateState(long version, ACell state) {
		java.util.List<covia.venue.migration.MigrationStep> steps = stateSteps();
		if (version < 0 || version >= steps.size()) {
			throw new IllegalStateException(NO_STATE_MIGRATION.formatted(getName(), version));
		}
		return steps.get((int) version).apply(state);
	}

	/**
	 * This adapter's state migration rules as plain data, for
	 * {@link covia.venue.VenueState#migrate(covia.venue.SecretStore.Keys, java.util.List)}: an embedder that
	 * migrates a venue itself passes its adapters' rules with it.
	 */
	public final covia.venue.VenueState.AdapterMigration stateMigration() {
		return new covia.venue.VenueState.AdapterMigration(getName(), stateVersion(), this::migrateState);
	}

	public static final String STATES_FOR_EVERY_VERSION = "Adapter '%s' is at state version %d: give its state at versions 0 to %d";
	public static final String STEPS_MISS_CURRENT = "Adapter '%s' state from version %d does not reach its state at version %d";
	public static final String STEP_FAILED = "Adapter '%s' state from version %d failed to migrate: %s";

	/**
	 * Checks this adapter's migration rules against its state at every version,
	 * oldest first, for the adapter's own tests: from each older version, the
	 * steps must reach the state given for {@link #stateVersion()}. An adapter
	 * that raises its version without a state for the new version fails the
	 * check, so its migration cannot go untested.
	 *
	 * @param statesByVersion this adapter's state at versions 0 to {@link #stateVersion()}
	 * @return null when the rules hold; otherwise the reason they do not
	 */
	public final String checkStateMigration(java.util.List<? extends ACell> statesByVersion) {
		long version = stateVersion();
		if (statesByVersion.size() != version + 1) return STATES_FOR_EVERY_VERSION.formatted(getName(), version, version);
		ACell current = statesByVersion.get((int) version);
		for (int from = 0; from < version; from++) {
			ACell state = statesByVersion.get(from);
			try {
				for (long v = from; v < version; v++) state = migrateState(v, state);
			} catch (RuntimeException e) {
				return STEP_FAILED.formatted(getName(), from, e.getMessage());
			}
			if (!java.util.Objects.equals(current, state)) return STEPS_MISS_CURRENT.formatted(getName(), from, version);
		}
		return null;
	}

	/**
	 * Remove user-associated durable state in the venue deletion transaction.
	 * Use only the supplied draft component: this callback may be retried and
	 * must perform no I/O, runtime changes, or writes through the live engine.
	 * Override when this adapter holds user associations: the framework does not
	 * interpret its schema. Unloaded adapters retain pending cleanup until activation.
	 * Called for disabled/uninstalled instances too; do not depend on install.
	 */
	public void deleteUserState(AString did, AdapterState state) {
		// Default for adapters with no user-associated state.
	}

	/**
	 * Remove what this adapter holds for an agent's own DID
	 * ({@code <owner>:g:<id>}) when the agent is deleted, in the transaction
	 * that runs it ({@link Engine#deleteAgentState}). The same rules as
	 * {@link #deleteUserState}: only the supplied draft component, no I/O, and
	 * idempotent, since every deletion of the agent calls it. State an adapter
	 * keeps for the agent under its owner's DID goes with the owner instead.
	 */
	public void deleteAgentState(AString agentDID, AdapterState state) {
		// Default for adapters with no agent-associated state.
	}

	/**
	 * Stop what this adapter runs for an agent, {@code <owner>:g:<id>}, after
	 * the deletion of what it held for the agent has committed
	 * ({@link #deleteAgentState}). Idempotent, since every deletion of the agent
	 * calls it, and called on disabled adapters too.
	 */
	public void onAgentDeleted(AString agentDID) {
		// Most adapters run nothing for an agent.
	}

	/**
	 * Stop user-owned workers and release external resources after deletion commits.
	 * Must be idempotent, including when runs overlap, as a repeated deletion or
	 * the adapter's replacement can make them; failures retain a durable retry marker and bar account
	 * recreation. Previous user state is supplied on first deletion only, and is
	 * null on recovery. Never use it to restore data. Called on disabled adapters
	 * too; an instance that has never been installed has no runtime to clean up.
	 */
	public void onUserDeleted(AString did, AMap<AString, ACell> previousUser) {
		// Most adapters have no user-owned runtime resources.
	}

	/**
	 * Durable component at {@code :adapters/<name>} within the venue value.
	 * The adapter owns its shape and may bind typed domain components to its cursor.
	 *
	 * <p>User-managed content does not belong here. Adapters should accept an
	 * ordinary caller-authorised path for that data (with a sane {@code w/...}
	 * default). Credentials a user supplies remain in {@code s/}, referred to
	 * here as {@code s/NAME}; credentials the adapter obtains and rotates itself
	 * belong here, sealed with {@link covia.venue.SecretStore#seal}.</p>
	 */
	protected final AdapterState adapterState() {
		AdapterState state=adapterState;
		if (state==null) throw new IllegalStateException(
			"Adapter state is unavailable before install: "+getName());
		return state;
	}

	/** Capture this view once when creating a user-owned worker. */
	protected final AdapterState adapterState(AString owner) {
		adapterState(); // require installation
		return engine.adapterState(getName(), java.util.Objects.requireNonNull(owner));
	}

	/**
	 * Override this method to install adapter-specific assets.
	 * Default implementation does nothing.
	 */
	protected void installAssets() {
		// Default implementation - subclasses can override
	}

	/**
	 * Helper method to install a single asset from a resource path.
	 *
	 * <p>Installs the asset without publishing an operation declaration. Use
	 * {@link #installOperation(String, AMap)} for named metadata discovery, or
	 * {@link #installAsset(String, String)} to also create an explicit catalogue
	 * binding at {@code /v/ops/&lt;catalogPath&gt;}.</p>
	 *
	 * @param resourcePath The resource path to read the asset from
	 */
	protected Hash installAsset(String resourcePath) {
		try {
			return installAsset(readResource(resourcePath));
		} catch (Exception e) {
			// A missing or unreadable adapter resource is a packaging bug — the
			// venue would boot with silently missing ops. Fail loudly by default,
			// matching the Engine.materialiseVOps policy; strictAssets=false
			// downgrades to a warning for test/debug scaffolding only.
			if (engine == null || engine.config().isStrictAssets()) {
				// For the operator, who reads it where the venue's start fails
				throw new IllegalStateException("Failed to install adapter asset from " + resourcePath + ": "
					+ FaultException.describe(faultOwner(), e), e);
			}
			log.warn("Failed to install asset from {} (tolerated: strictAssets=false)", resourcePath, e);
			return null;
		}
	}

	/**
	 * Reads an adapter resource, resolving against the ADAPTER's own
	 * classloader first — a module-packaged adapter (see
	 * {@link covia.venue.Modules}) finds its asset JSONs inside its module
	 * jar, which the venue's classloader cannot see into. Falls back to the
	 * venue classpath for built-in adapters.
	 *
	 * @param resourcePath The resource path, e.g. {@code /adapters/sql/query.json}
	 * @return The resource content
	 * @throws java.io.IOException If the resource cannot be found or read
	 */
	protected convex.core.data.AString readResource(String resourcePath) throws java.io.IOException {
		java.io.InputStream is = getClass().getResourceAsStream(resourcePath);
		if (is == null) return convex.core.util.Utils.readResourceAsAString(resourcePath);
		try (is) {
			return convex.core.data.Strings.fromStream(is);
		}
	}

	/**
	 * Installs an asset and registers it in the venue's operation catalog
	 * at {@code /v/ops/&lt;catalogPath&gt;}.
	 *
	 * <p>The catalog path is the user-facing name of the operation,
	 * decoupled from {@code operation.adapter} (which is internal dispatch
	 * info). Per OPERATIONS.md §7, adapters declare the catalog path
	 * explicitly rather than having the venue derive it from the dispatch
	 * string.</p>
	 *
	 * <p>Validation:</p>
	 * <ul>
	 *   <li>Each segment matches {@code ^[a-z][a-z0-9-]*$}</li>
	 *   <li>No segment is {@code .} or {@code ..}</li>
	 *   <li>No two adapters install at the same {@code /v/ops/} path</li>
	 * </ul>
	 *
	 * <p>Invalid paths log a warning and skip the catalog entry; the asset
	 * still lives in the venue CAS and remains callable by hash.</p>
	 *
	 * @param catalogPath The path under {@code /v/ops/} to install at
	 *                    (e.g. {@code "json/merge"})
	 * @param resourcePath The resource path to read the asset from
	 * @return The asset hash, or {@code null} if installation failed
	 */
	protected Hash installAsset(String catalogPath, String resourcePath) {
		return installAssetAt("v/ops/", catalogPath, resourcePath);
	}

	/** Installs constructed operation metadata at a catalog path. */
	protected Hash installAsset(String catalogPath, AMap<AString, ACell> metadata) {
		Hash hash = installAsset(metadata);
		if (hash == null) return null;
		if (!isValidCatalogPath(catalogPath)) {
			throw new IllegalArgumentException("Invalid catalog path: " + catalogPath);
		}
		declare("v/ops/", catalogPath, hash);
		return hash;
	}

	/**
	 * Publishes a named operation with its full asset metadata, without creating
	 * a catalogue path. Names are local to this adapter and are opaque map keys.
	 * Call during {@link #installAssets()}; invocation uses the metadata itself.
	 * @param name Adapter-local discovery name
	 * @param metadata Complete operation asset metadata
	 * @return Hash of the stored asset (not part of the discovery representation)
	 */
	protected Hash installOperation(String name, AMap<AString, ACell> metadata) {
		validateOperation(name, metadata);
		Hash hash = installAsset(metadata);
		warnIfInputIsNotAnObject(getName() + ":" + name, hash);
		operations = operations.assoc(Strings.create(name), metadata);
		return hash;
	}

	private void validateOperation(String name, AMap<AString, ACell> metadata) {
		if (name == null || name.isBlank()) throw new IllegalArgumentException(INVALID_OPERATION_NAME);
		if (metadata == null || !(metadata.get(Fields.OPERATION) instanceof AMap)) {
			throw new IllegalArgumentException(INVALID_OPERATION_METADATA);
		}
		AMap<AString, ACell> existing = operations.get(Strings.create(name));
		if (existing != null && !existing.equals(metadata)) {
			throw new IllegalArgumentException(DUPLICATE_OPERATION_NAME + name);
		}
	}

	/**
	 * Installs a non-primitive example asset (e.g. a demo orchestration or a
	 * pre-canned sample). The asset is stored in the venue CAS and remains
	 * callable by hash, but is NOT registered in {@code /v/ops/}. Per
	 * OPERATIONS.md §7, only adapter primitives belong in the catalog.
	 *
	 * @param resourcePath Resource path of the asset JSON
	 * @return The asset hash, or {@code null} if installation failed
	 */
	protected Hash installExampleAsset(String resourcePath) {
		return installAsset(resourcePath);
	}

	/**
	 * Installs a test-only operation under {@code /v/test/ops/<catalogPath>}.
	 * This keeps the test ops in their own sub-namespace under {@code /v/test/}
	 * — hidden by default from {@code /v/ops/} listings while still callable
	 * via the explicit path. Per OPERATIONS.md §7.
	 *
	 * @param catalogPath The path under {@code /v/test/ops/} (e.g. {@code "echo"})
	 * @param resourcePath Resource path of the asset JSON
	 * @return The asset hash, or {@code null} if installation failed
	 */
	protected Hash installTestAsset(String catalogPath, String resourcePath) {
		return installAssetAt("v/test/ops/", catalogPath, resourcePath);
	}

	/**
	 * Installs an agent template under {@code /v/agents/templates/<catalogPath>}.
	 * Templates are ordinary content-addressed assets with reusable construction
	 * data under their {@code agent.config} facet. {@code agent:create} accepts
	 * the catalog path as one ordered config layer; resolution uses the standard
	 * lattice/asset path machinery, with no template-only lookup subsystem.
	 *
	 * @param catalogPath The template name (e.g. {@code "manager"})
	 * @param resourcePath Resource path of the template JSON
	 * @return The asset hash, or {@code null} if installation failed
	 */
	protected Hash installAgentTemplate(String catalogPath, String resourcePath) {
		return installAssetAt("v/agents/templates/", catalogPath, resourcePath);
	}

	/**
	 * Installs a venue skill under {@code /v/skills/<catalogPath>}. Skills are
	 * asset metadata maps (name, description, optional {@code skill} facet)
	 * discovered via the {@code v/skills} source and loaded by agents with
	 * {@code skill_load} — see {@code venue/docs/SKILLS.md}. The materialised
	 * catalog entry is the metadata; a skill whose body is content (rather
	 * than its description or a {@code content.dlfs} binding) needs that
	 * content stored in the CAS separately.
	 *
	 * @param catalogPath The skill name (e.g. {@code "summarise"})
	 * @param resourcePath Resource path of the skill metadata JSON
	 * @return The asset hash, or {@code null} if installation failed
	 */
	protected Hash installSkill(String catalogPath, String resourcePath) {
		return installAssetAt("v/skills/", catalogPath, resourcePath);
	}

	/**
	 * Installs constructed model-operation metadata under
	 * {@code /v/models/<provider>/<model-id>}.
	 *
	 * <p>The provider segment uses the ordinary catalog grammar. Model-id
	 * segments additionally allow the punctuation commonly used by model
	 * vendors ({@code . _ : + @ -}) and may be nested, as in
	 * {@code openrouter/anthropic/claude-sonnet-5}. A model path may not be a
	 * prefix of another model path because lattice nodes cannot be both an asset
	 * and a directory.</p>
	 *
	 * @param catalogPath provider and model id below {@code v/models/}
	 * @param metadata complete invocable operation metadata for the model
	 * @return the installed asset hash
	 */
	protected Hash installModel(String catalogPath, AMap<AString, ACell> metadata) {
		if (!isValidModelCatalogPath(catalogPath)) {
			throw new IllegalArgumentException("Invalid model catalog path: " + catalogPath);
		}
		String path = "v/models/" + catalogPath;
		for (String existing : pendingCatalogEntries.keySet()) {
			if (!existing.startsWith("v/models/")) continue;
			if (existing.equals(path) || existing.startsWith(path + "/") || path.startsWith(existing + "/")) {
				throw new IllegalArgumentException("Conflicting model catalog paths: "
					+ existing.substring("v/models/".length()) + " and " + catalogPath);
			}
		}
		Hash hash = installAsset(metadata);
		if (hash != null) declare("v/models/", catalogPath, hash);
		return hash;
	}

	/**
	 * Installs a test model, built as {@link #installModel} builds a model,
	 * under {@code /v/test/models/<catalogPath>}: beside the test operations
	 * and out of the venue's model catalog.
	 *
	 * @param catalogPath the model's path below {@code v/test/models/}
	 * @param metadata complete invocable operation metadata for the model
	 * @return the installed asset hash
	 */
	protected Hash installTestModel(String catalogPath, AMap<AString, ACell> metadata) {
		if (!isValidCatalogPath(catalogPath)) {
			throw new IllegalArgumentException("Invalid catalog path: " + catalogPath);
		}
		Hash hash = installAsset(metadata);
		if (hash != null) declare("v/test/models/", catalogPath, hash);
		return hash;
	}

	/**
	 * Shared implementation: install the asset, validate the catalog path, and
	 * declare it for the venue to publish with the registration.
	 */
	private Hash installAssetAt(String prefix, String catalogPath, String resourcePath) {
		Hash hash = installAsset(resourcePath);
		if (hash == null) return null;

		if (!isValidCatalogPath(catalogPath)) {
			log.warn("Invalid catalog path '{}' for resource {} — asset stored in CAS only",
				catalogPath, resourcePath);
			return hash;
		}

		declare(prefix, catalogPath, hash);
		return hash;
	}

	/**
	 * Catalog entries collected during {@link #installAsset(String, String)}
	 * and {@link #installTestAsset(String, String)} calls, awaiting
	 * materialisation by {@link covia.venue.Engine#materialiseVOps}. Maps the
	 * full target path (e.g. {@code "v/ops/json/merge"} or
	 * {@code "v/test/ops/echo"}) to the asset hash.
	 */
	public final java.util.Map<String, Hash> pendingCatalogEntries = new java.util.LinkedHashMap<>();

	/**
	 * The adapter-owned mirror of everything this adapter installs, keyed by
	 * its {@code v/adapters/<name>/…} path: operations under {@code ops/}
	 * (with the adapter's own name prefix dropped — {@code v/ops/telegram/send}
	 * → {@code v/adapters/telegram/ops/send}), skills under {@code skills/},
	 * agent templates under {@code templates/}. Same asset hashes as
	 * {@link #pendingCatalogEntries} — the lattice shares the values — so an
	 * adapter's subtree is a complete, invocable view of what it offers, and
	 * it is published and retracted with the adapter as one unit alongside
	 * {@code info} and {@code config}.
	 */
	public final java.util.Map<String, Hash> ownedCatalogEntries = new java.util.LinkedHashMap<>();

	/** Records a catalog declaration at its canonical path and in this adapter's own subtree. */
	private void declare(String prefix, String catalogPath, Hash hash) {
		if ("v/ops/".equals(prefix) || "v/test/ops/".equals(prefix)) {
			warnIfInputIsNotAnObject(prefix + catalogPath, hash);
			String name = catalogPath.startsWith(getName() + "/")
				? catalogPath.substring(getName().length() + 1) : catalogPath;
			AMap<AString, ACell> metadata = installedMetadata(hash);
			// Legacy catalogue declarations are permissive and their adapter-owned
			// mirror uses last-declaration precedence. Discovery must not turn a
			// previously valid installation into a failure when local names collide.
			if (metadata != null && metadata.get(Fields.OPERATION) instanceof AMap) {
				operations = operations.assoc(Strings.create(name), metadata);
			}
		}
		pendingCatalogEntries.put(prefix + catalogPath, hash);
		ownedCatalogEntries.put(ownedPath(prefix, catalogPath), hash);
	}

	/**
	 * A Covia operation may take any JSON value, but every tool protocol the
	 * venue projects operations into (MCP {@code inputSchema}, provider tool
	 * use) requires an object. An operation whose declared input type excludes
	 * {@code object} is therefore published and callable as an operation, and
	 * advertised as a tool best-effort, but a tool client may reject the schema
	 * or send an object the operation cannot use — so the author is told at
	 * install. An absent input schema is not warned about: the projection
	 * advertises an unconstrained object, which such an operation accepts.
	 */
	private void warnIfInputIsNotAnObject(String path, Hash hash) {
		ACell type = RT.getIn(installedMetadata(hash), Fields.OPERATION, Fields.INPUT, Fields.TYPE);
		if (type == null) return;
		boolean admitsObject = Fields.OBJECT.equals(type);
		if (!admitsObject && type instanceof AVector<?> types) {
			for (long i = 0; i < types.count(); i++) {
				if (Fields.OBJECT.equals(types.get(i))) { admitsObject = true; break; }
			}
		}
		if (admitsObject) return;
		log.warn("Operation {} declares input type {} rather than an object. It is published and "
			+ "callable as an operation, and advertised as a tool best-effort, but MCP and provider "
			+ "tool schemas require object inputs, so tool clients may reject it or send an object "
			+ "it cannot use.", path, JSON.print(type));
	}

	/** {@code v/adapters/<name>/<kind>/<rel>} for a canonical catalog declaration. */
	String ownedPath(String prefix, String catalogPath) {
		String kind = switch (prefix) {
			case "v/ops/", "v/test/ops/" -> "ops";
			case "v/skills/" -> "skills";
			case "v/agents/templates/" -> "templates";
			default -> prefix.substring("v/".length(), prefix.length() - 1).replace('/', '-');
		};
		String name = getName();
		String rel = catalogPath;
		if (rel.startsWith(name + "/")) rel = rel.substring(name.length() + 1);
		// Skills flatten: the adapter's own skills/ directory must be a usable
		// SKILLSET (a flat directory of skills), so a grouped canonical path
		// such as "data/workspace" mirrors as "workspace" rather than nesting a
		// directory inside it. Skills and directories are separate kinds and
		// must not be mixed — see venue/docs/SKILLS.md §4.1.
		if ("skills".equals(kind)) rel = rel.substring(rel.lastIndexOf('/') + 1);
		return "v/adapters/" + name + "/" + kind + "/" + rel;
	}

	/**
	 * This adapter's configuration as it is safe to publish at
	 * {@code v/adapters/<name>/config}. Nothing is published unless the adapter
	 * says so: the default is null (no record). An adapter that has public
	 * settings overrides this and returns exactly the keys it wants seen —
	 * {@link #publicConfig(String...)} picks named top-level keys from the
	 * effective configuration ({@link Engine#adapterConfig}) — and never a
	 * credential, endpoint or anything else an operator would not put on the
	 * venue's public bulletin board.
	 *
	 * @return the publishable configuration, or null for none
	 */
	public AMap<AString, ACell> publicConfig() {
		return null;
	}

	/**
	 * The named top-level keys of this adapter's effective configuration, for
	 * {@link #publicConfig()} overrides: an explicit allow-list, no guessing.
	 *
	 * @param keys top-level configuration keys that are public
	 * @return those keys that are present, in order; empty when none are
	 */
	protected AMap<AString, ACell> publicConfig(String... keys) {
		AMap<AString, ACell> cfg = (engine != null) ? engine.adapterConfig(getName()) : null;
		AMap<AString, ACell> out = Maps.empty();
		if (cfg == null) return out;
		for (String key : keys) {
			AString k = Strings.create(key);
			ACell v = cfg.get(k);
			if (v != null) out = out.assoc(k, v);
		}
		return out;
	}


	/**
	 * Returns this adapter's explicit operation names mapped to complete asset
	 * metadata. This immutable discovery map has no dependency on mutable venue
	 * paths and excludes skills, templates, models and unpublished example assets.
	 * A slash in a name is part of the key, not a nested catalogue to traverse.
	 * @return Adapter-local name to full operation asset metadata
	 */
	public AMap<AString, AMap<AString, ACell>> getOperations() {
		return operations;
	}

	/**
	 * Returns the catalog paths of this adapter's installed <em>operations</em>
	 * ({@code v/ops/...} and {@code v/test/ops/...} entries), in installation
	 * order. Non-operation catalog entries such as agent templates
	 * ({@code v/agents/templates/...}) are excluded — they are config assets,
	 * not invocable operations.
	 *
	 * @return List of full catalog paths, each invocable via {@code grid:run}
	 * This binding list also supplies the legacy adapter-info and count APIs.
	 * Use {@link #getOperations()} for path-independent metadata discovery.
	 */
	public java.util.List<String> getOperationPaths() {
		java.util.ArrayList<String> paths = new java.util.ArrayList<>();
		for (String path : pendingCatalogEntries.keySet()) {
			if (path.startsWith("v/ops/") || path.startsWith("v/test/ops/")) {
				paths.add(path);
			}
		}
		return paths;
	}

	/**
	 * Validates a catalog path: non-empty {@code /}-separated segments,
	 * each matching {@code [a-z][a-z0-9-]*}, no {@code .} or {@code ..}.
	 */
	private static boolean isValidCatalogPath(String catalogPath) {
		if (catalogPath == null || catalogPath.isEmpty()) return false;
		String[] segments = catalogPath.split("/", -1);
		for (String seg : segments) {
			if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
			if (!seg.matches("^[a-z][a-z0-9-]*$")) return false;
		}
		return true;
	}

	/** Model paths are {@code <provider>/<vendor-model-id>}. */
	private static boolean isValidModelCatalogPath(String catalogPath) {
		if (catalogPath == null || catalogPath.isEmpty()) return false;
		String[] segments = catalogPath.split("/", -1);
		if (segments.length < 2 || !segments[0].matches("^[a-z][a-z0-9-]*$")) return false;
		for (int i = 1; i < segments.length; i++) {
			String seg = segments[i];
			if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
			if (!seg.matches("^[A-Za-z0-9][A-Za-z0-9._:+@-]*$")) return false;
		}
		return true;
	}

	/**
	 * Helper method to install a constructed asset.
	 * @param meta Constructed asset metadata
	 * @return Hash of the installed asset
	 */
	protected Hash installAsset(AMap<AString,ACell> meta) {
		return installAsset(JSON.printPretty(meta));
	}

	/**
	 * Installs an asset from its metadata text: records it among this
	 * adapter's assets under its id, the hash of the parsed metadata. Nothing
	 * is written here: the venue stores an adapter's installed assets when it
	 * publishes the registration (docs/ADAPTERS.md, Lifecycle).
	 *
	 * @param metaString JSON metadata text
	 * @return The asset's id
	 * @throws IllegalArgumentException if the text is not a JSON object
	 */
	protected Hash installAsset(AString metaString) {
		AMap<AString, ACell> meta = parseMetadata(metaString);
		if (meta == null) throw new IllegalArgumentException(Assets.NOT_AN_OBJECT);
		Hash assetHash = meta.getHash();
		installedAssets = installedAssets.assoc(assetHash, metaString);
		return assetHash;
	}

	/**
	 * Parsed installed metadata, keyed by the hash of its JSON text. Every
	 * venue in a JVM installs the same built-in texts, so each is parsed once
	 * per JVM rather than at every venue start. Values are soft: the GC
	 * reclaims a parse no venue still holds, and the next use parses again.
	 */
	private static final SoftCache<Hash, AMap<AString, ACell>> PARSED_METADATA = new SoftCache<>();

	/** The parse of installed metadata text, or null if it is not a JSON object. */
	private static AMap<AString, ACell> parseMetadata(AString metaString) {
		Hash key = metaString.getHash();
		AMap<AString, ACell> meta = PARSED_METADATA.get(key);
		if (meta == null) {
			meta = RT.ensureMap(JSON.parse(metaString));
			if (meta != null) PARSED_METADATA.put(key, meta);
		}
		return meta;
	}

	/**
	 * The parsed metadata of an asset this adapter installed.
	 * @param hash The asset's id
	 * @return The metadata, or null if this adapter installed no such asset
	 */
	public AMap<AString, ACell> installedMetadata(Hash hash) {
		AString metaString = installedAssets.get(hash);
		return (metaString == null) ? null : parseMetadata(metaString);
	}

	    /**
     * Returns the name of this adapter.
     * @return The adapter name (e.g. "mcp")
     */
    public abstract String getName();

    /**
     * Returns a description of what this adapter is used for.
     * This should be a compelling, LLM-friendly description that explains
     * the adapter's purpose and capabilities.
     * @return A description of the adapter's functionality
     */
    public abstract String getDescription();

    /**
     * Returns the index of assets installed by this adapter.
     * @return Index mapping asset Hash to asset metadata
     */
    public Index<Hash, AString> getInstalledAssets() {
        return installedAssets;
    }

    // ========== Metadata Utility Methods ==========

    /**
     * Extracts the sub-operation name from operation metadata.
     * E.g. for metadata with {@code operation.adapter = "test:echo"}, returns {@code "echo"}.
     *
     * @param meta The operation metadata map
     * @return The sub-operation name, or null if not found
     */
    public static String getSubOperation(AMap<AString, ACell> meta) {
        if (meta == null) return null;
        AString adapterOp = RT.ensureString(RT.getIn(meta, "operation", "adapter"));
        if (adapterOp == null) return null;
        String s = adapterOp.toString();
        int colon = s.indexOf(':');
        return (colon >= 0) ? s.substring(colon + 1) : s;
    }

    /**
     * Builds the absolute, scheme-qualified capability resource for a
     * root/drive-addressed adapter op: {@code "<scheme>://<authority>/<path>"}.
     * A null authority yields the bare {@code "<scheme>://"} namespace resource;
     * the path's leading slash is stripped so grants compose by prefix
     * ({@code "file://scratch/"} covers {@code "file://scratch/notes.txt"}).
     *
     * <p>The single source for the {@code file://} and {@code dlfs://} capability
     * resource: the boundary's name-keyed {@code extractResource} has been
     * retired, so each adapter builds its own resource here at its enforcement
     * point.</p>
     */
    protected static String schemeResource(String scheme, AString authority, AString path) {
        if (authority == null) return scheme + "://";
        String p = (path == null) ? "" : path.toString();
        if (p.startsWith("/")) p = p.substring(1);
        return scheme + "://" + authority + "/" + p;
    }

    /** Permission to look up and run an arbitrary operation reference. */
    protected static final AString INVOKE = Abilities.INVOKE;

    /**
     * Extracts the full {@code adapter:operation} string from operation metadata.
     * E.g. for metadata with {@code operation.adapter = "test:echo"}, returns {@code "test:echo"}.
     *
     * @param meta The operation metadata map
     * @return The full adapter:operation string, or null if not found
     */
    public static String getAdapterOperation(AMap<AString, ACell> meta) {
        if (meta == null) return null;
        AString adapterOp = RT.ensureString(RT.getIn(meta, "operation", "adapter"));
        return (adapterOp != null) ? adapterOp.toString() : null;
    }

    /**
     * Extracts the adapter name from operation metadata.
     * E.g. for metadata with {@code operation.adapter = "test:echo"}, returns {@code "test"}.
     *
     * @param meta The operation metadata map
     * @return The adapter name, or null if not found
     */
    public static String getAdapterName(AMap<AString, ACell> meta) {
        String full = getAdapterOperation(meta);
        if (full == null) return null;
        int colon = full.indexOf(':');
        return (colon >= 0) ? full.substring(0, colon) : full;
    }

    // ========== Invocation Interface ==========

    /**
     * Invoke an operation with resolved metadata and request context, returning a future.
     *
     * <p>This is the primary invocation interface. The engine resolves all operation
     * reference forms to metadata before dispatching — meta is always non-null.
     * Adapters use {@link #getSubOperation(AMap)} to extract their sub-operation
     * from the metadata rather than parsing a raw operation string.
     *
     * @param ctx Request context, including caller and current Job
     * @param meta The operation metadata (never null)
     * @param input The input parameters
     * @return A CompletableFuture that will complete with the result
     */
    public abstract CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input);

    /**
     * Invoke an operation with resolved metadata, request context, and job.
     *
     * <p>This is the primary job-aware invocation interface. The engine resolves all
     * operation reference forms to metadata before dispatching — meta is always non-null.
     *
     * <p>The default implementation wires the {@link #invokeFuture(RequestContext, AMap, ACell)}
     * result to the job lifecycle. Override for adapters that need direct job control
     * (e.g. multi-turn, caller DID propagation, orchestration).
     *
     * <p><b>Timeout policy:</b> Jobs intentionally have NO framework-level timeout.
     * Jobs can be long-running (days, weeks, or months for workflows, orchestrations,
     * or human-in-the-loop processes). Individual adapters SHOULD apply IO-level timeouts
     * on their external calls (HTTP requests, LLM API calls, etc.) to prevent network-level
     * hangs, but must not impose blanket timeouts on the job lifecycle.
     *
     * @param job The Job prepared to run
     * @param ctx Request context, including caller and current Job
     * @param meta The operation metadata (never null)
     * @param input The input parameters
     */
    public void invoke(Job job, RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
        // Default one-shot: wire future to job lifecycle
		job.start(() -> {
			CompletableFuture<ACell> invocation;
			try {
				invocation = invokeFuture(ctx, meta, input);
				if (invocation == null) invocation = CompletableFuture.completedFuture(null);
			} catch (CancellationException e) {
				job.cancel();
				throw e;
			} catch (RuntimeException | Error e) {
				// The adapter's own failure, reported once by its Job; the caller
				// that started the Job receives the same report
				CoviaException reported = job.report(e);
				job.fail(reported);
				throw reported;
			}
			bridgeToJob(job, invocation);
		});
	}

	/**
	 * What an operation of this adapter passes on to another operation that its
	 * caller names in {@code input}, or null when it runs none. The venue asks
	 * before it records a job, and hides in the record what the other operation
	 * declares secret, however deep operations are nested. An adapter that runs
	 * an operation its caller names, with input its caller gives, answers here,
	 * since the operation's own metadata cannot name the other's fields.
	 *
	 * <p>It answers from {@code input} alone, whatever its shape, and does
	 * nothing: the operation has not started, and may yet be refused.</p>
	 *
	 * @param ctx The request, in which no capability gate runs
	 * @param meta The operation's metadata
	 * @param input Its input, with its defaults applied
	 */
	public PassedInput passesOn(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		return null;
	}

	/**
	 * The job on this venue whose output an operation of this adapter returns
	 * as its own, as one that waits for a job's result does, or null when it
	 * returns none. Asked as {@link #passesOn} is, so that the record hides in
	 * the output what that job's own record hides.
	 *
	 * @param meta The operation's metadata
	 * @param input Its input, with its defaults applied
	 */
	public Blob returnsOutputOf(AMap<AString, ACell> meta, ACell input) {
		return null;
	}

	/**
	 * Selects the result future exposed by {@code run}/{@code invokeInternal}
	 * after this adapter has been invoked with a Job. Most operations expose the
	 * Job's eventual output directly. Adapters may override when the operation's
	 * declared result contract includes an earlier snapshot (for example,
	 * {@code agent:request} with a bounded wait).
	 */
	public CompletableFuture<ACell> resultFuture(Job job,
			AMap<AString, ACell> meta, ACell input) {
		return job.future();
	}

	// ===== Durability: recovery at boot, suspension at shutdown =====

	/** Recovery message for a durable Job that never began executing. */
	public static final String RESTARTED_BEFORE_START =
		"Venue restarted before execution began — retry if desired";

	/** Recovery message for a durable Job interrupted mid-execution. */
	public static final String RESTARTED_DURING_EXECUTION =
		"Venue restarted during execution — effects may or may not have applied;"
		+ " verify state before retrying";

	/** Cancellation reason for in-process work ended by venue shutdown. */
	public static final String VENUE_SHUT_DOWN = "Venue shut down";

	/**
	 * Called once at boot, before the venue serves requests, for every
	 * non-terminal durable Job whose operation this adapter owns. The Job
	 * carries its persisted record and every verb; whatever state it is in
	 * when this returns is the durable truth. The default never re-executes:
	 * {@code PENDING} and {@code STARTED} fail with a message the caller can
	 * act on, the paused family is restored live. Override to re-attach to
	 * work that continued outside this process (poll a remote job again,
	 * re-arm a timer) or to retry an operation the adapter knows is
	 * idempotent, and call {@code super} for the cases not handled.
	 *
	 * @param job the recovered Job
	 */
	public void recoverJob(Job job) {
		defaultRecover(job);
	}

	/**
	 * Called at shutdown for every active Job whose operation this adapter
	 * owns and which is still in flight once the grace window has passed.
	 * In-process execution is bounded and ends with the process; a wait on
	 * something outside it is state, not a thread. The default pauses a Job
	 * this adapter can suspend ({@link #canPause}) and cancels any other
	 * {@code PENDING}/{@code STARTED}
	 * Job with {@link #VENUE_SHUT_DOWN}; the paused family is left as is.
	 * Override to record a durable wait and let the thread go; whatever
	 * remains non-terminal is handed to {@link #recoverJob} at the next boot.
	 *
	 * @param job the in-flight Job
	 */
	public void suspendJob(Job job) {
		defaultSuspend(job);
	}

	/** The framework's recovery rule, also applied when a Job's adapter is absent. */
	public static void defaultRecover(Job job) {
		AString status = job.getStatus();
		if (Status.PENDING.equals(status)) {
			job.fail(RESTARTED_BEFORE_START);
		} else if (Status.STARTED.equals(status)) {
			job.fail(RESTARTED_DURING_EXECUTION);
		}
	}

	/** The framework's suspension rule, also applied when a Job's adapter is absent. */
	public static void defaultSuspend(Job job) {
		if (job.isFinished() || job.isPaused()) return;
		if (job.isPausable()) {
			job.pause();
		} else {
			job.cancel(VENUE_SHUT_DOWN);
		}
	}

	// ===== Shared future -> Job completion bridge =====

	/**
	 * Bridge a future to a Job's lifecycle: record it as the Job's running work
	 * ({@link #runs}), so cancelling the Job cancels it, then settle the Job
	 * when the future completes. The canonical one-shot completion path.
	 * Adapters that manage their own cancellation (e.g. a remote cancel) stop
	 * it in {@link #stop} and call {@link #completeFromJobFuture} instead.
	 */
	protected void bridgeToJob(Job job, CompletableFuture<ACell> future) {
		runs(job, future);
		completeFromJobFuture(job, future);
	}

	/**
	 * As {@link #bridgeToJob}, for a Job whose result is another Job's, which
	 * it ran or waited for: when that Job did not complete, this one fails with
	 * its error, code and info.
	 */
	protected final void bridgeResultToJob(Job job, CompletableFuture<ACell> future) {
		// Cancelling the Job cancels the future itself, so a run it started ends too
		runs(job, future);
		completeFromJobFuture(job, future.whenComplete((result, error) -> {
			if (error != null && unwrap(error) instanceof JobFailedException failed) {
				job.fail(failed.getErrorCode(), job.report(failed).getMessage(), failed.getInfo());
			}
		}));
	}

	// ===== Ending a job: its links and its running work =====

	/** Work this adapter is running for its jobs, by job id: what {@link #stop} cancels. */
	private final java.util.concurrent.ConcurrentHashMap<convex.core.data.Blob, java.util.concurrent.Future<?>> work =
		new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Records {@code future} as the work this adapter is running for
	 * {@code job}, until the job ends. Cancelling the job cancels it, with
	 * interruption: pass a {@link java.util.concurrent.Future} from
	 * {@code ExecutorService.submit} for work that must be interrupted, since a
	 * {@link CompletableFuture} ignores it. A job that has already been
	 * cancelled stops the work at once.
	 */
	protected final void runs(Job job, java.util.concurrent.Future<?> future) {
		convex.core.data.Blob id = job.getID();
		work.put(id, future);
		if (job.isFinished()) {
			stopWork(job);
			return;
		}
		CompletableFuture<ACell> outcome = job.future();
		outcome.whenComplete((result, error) -> {
			// Whoever cancels a run cancels its future, which then cancels the Job.
			// A thread waiting on that future can get here first, so the work ends here too
			if (work.remove(id, future) && outcome.isCancelled()) future.cancel(true);
		});
	}

	private void stopWork(Job job) {
		java.util.concurrent.Future<?> future = work.remove(job.getID());
		if (future != null) future.cancel(true);
	}

	/**
	 * Ends what this adapter linked to {@code job}, in the transaction that
	 * cancels it: a request it opened, a task it queued. The job's handle calls
	 * it once, with the data this adapter keeps for the job
	 * ({@link covia.venue.JobManager#adapterData}), or null when it keeps none.
	 * It must be a pure edit of {@code draft}, since the transaction may be
	 * retried; work to stop belongs in {@link #stop}. The default links nothing.
	 *
	 * @param draft The cancelling transaction's venue
	 * @param job The job being cancelled
	 * @param adapterData What this adapter keeps for the job, or null
	 */
	public void cancelIn(covia.venue.VenueState draft, Job job, AMap<AString, ACell> adapterData) {
		// Nothing linked by default
	}

	/**
	 * Stops {@code job}'s running work once its cancellation has committed.
	 * The job's handle calls it once. The default cancels the work recorded by
	 * {@link #runs}; an adapter with other running work stops that too and
	 * calls this.
	 *
	 * @param job The cancelled job
	 */
	public void stop(Job job) {
		stopWork(job);
	}

	// ===== Suspending a job's work =====

	/**
	 * Whether this adapter can suspend {@code job}'s work and restart it later.
	 * Saying so makes the job pausable, and venue shutdown pauses it rather than
	 * cancelling it. The default suspends nothing.
	 *
	 * @param job The job
	 * @return true when {@link #pause} would suspend its work
	 */
	public boolean canPause(Job job) {
		return false;
	}

	/**
	 * Suspends {@code job}'s work, once its pause has committed. The job's handle
	 * calls it once for each pause; a throw fails the job.
	 *
	 * @param job The paused job
	 */
	public void pause(Job job) {
		// Nothing to suspend by default
	}

	/**
	 * Whether this adapter can restart {@code job}'s suspended work through the
	 * generic resume path. A job it cannot restart advances only by message
	 * delivery. The default restarts nothing.
	 *
	 * @param job The job
	 * @return true when {@link #resume} would restart its work
	 */
	public boolean canResume(Job job) {
		return false;
	}

	/**
	 * Restarts {@code job}'s suspended work, once its resume has committed. It
	 * sees the job STARTED and may complete or suspend it again at once. The
	 * job's handle calls it once for each resume; a throw fails the job.
	 *
	 * @param job The resumed job
	 */
	public void resume(Job job) {
		// Nothing to restart by default
	}

	/**
	 * Settle a Job when {@code future} completes, without recording it as the
	 * Job's running work. Use when the adapter stops the work itself.
	 */
	protected static void completeFromJobFuture(Job job, CompletableFuture<ACell> future) {
		future.whenComplete((result, error) -> {
			try {
				settleJob(job, result, error);
			} catch (RuntimeException | Error failure) {
				// Recording the outcome can fail before it commits. That is the
				// venue's fault, not the adapter's; do not strand the Job on an
				// ignored dependent future.
				job.fail(FaultException.within(RECORDING_OUTCOME, FaultException.VENUE, failure));
			}
		});
	}

	/** What failed, when the venue cannot record an operation's outcome. */
	public static final String RECORDING_OUTCOME = "Recording the operation's outcome";

	/**
	 * Map a completed {@code (result, error)} pair onto Job verbs — the single
	 * place completion, cancellation and failure are decided. Terminal
	 * stickiness makes this safe after a racing cancel/complete.
	 */
	protected static void settleJob(Job job, ACell result, Throwable error) {
		if (error == null) {
			job.completeWith(result);
		} else if (unwrap(error) instanceof CancellationException) {
			job.cancel();
		} else {
			// A fault in the adapter is reported, and logged, by the Job (Job.report)
			job.fail(error);
		}
	}

	/** Unwrap {@code CompletionException}/{@code ExecutionException} wrappers to the root cause. */
	protected static Throwable unwrap(Throwable t) {
		Throwable cause = t;
		while ((cause instanceof java.util.concurrent.CompletionException
				|| cause instanceof java.util.concurrent.ExecutionException)
				&& cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		return cause;
	}

	/**
	 * Awaits an internal call's result for up to {@code timeoutMs}. A failure
	 * the call states passes on as its own type; no answer in time is
	 * {@link UnavailableException}; an interrupt cancels the wait. A checked
	 * failure passes on wrapped, as the venue fault it is.
	 *
	 * @param what the call awaited, as named in the timeout's reason
	 */
	public static <T> T await(CompletableFuture<T> result, long timeoutMs, String what) {
		try {
			return result.get(timeoutMs, TimeUnit.MILLISECONDS);
		} catch (ExecutionException e) {
			if (e.getCause() instanceof RuntimeException failure) throw failure;
			throw new CompletionException(e.getCause());
		} catch (TimeoutException e) {
			throw new UnavailableException(what + " did not answer within " + timeoutMs + "ms", e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new CancellationException("Interrupted awaiting " + what);
		}
	}

	/** Follows an unexpected class-loading failure's description: what the operator can do. */
	public static final String CLASS_NOT_LOADED = " — a class could not be loaded; if a jar was rebuilt or "
		+ "replaced while the venue was running, restart the venue";

	/**
	 * The cause of a failure as this adapter states it, after its own words for
	 * what failed: a Covia exception's reason, or an unexpected exception in
	 * this adapter by its type, never its text, logged here once
	 * ({@link FaultException#cause}). To fail a Job, pass the failure to
	 * {@link Job#fail(Throwable)}, which names the operation too.
	 */
	public String describeFailure(Throwable t) {
		if (t == null) return "Operation failed without an error detail";
		Throwable cause = unwrap(t);
		String text = FaultException.cause(faultOwner(), cause);
		if (cause instanceof LinkageError) text += CLASS_NOT_LOADED;
		return conciseDetail(text, MAX_FAILURE_CHARS);
	}

	/**
	 * Whose code it is, as this adapter's fault reports name it
	 * ({@link FaultException#ADAPTER}). A scope that logs a failure itself
	 * describes it with {@code FaultException.describe(faultOwner(), e)}.
	 */
	public String faultOwner() {
		return FaultException.ADAPTER.formatted(getName());
	}

	/** A remote's code or request id fit to quote in a message: an identifier, never free text. */
	private static final java.util.regex.Pattern IDENTIFIER = java.util.regex.Pattern.compile("[A-Za-z0-9._:-]{1,80}");

	/**
	 * A remote's error code or request id if it reads as an identifier, else
	 * null (ERRORS.md).
	 */
	public static String identifier(String value) {
		return (value != null && IDENTIFIER.matcher(value).matches()) ? value : null;
	}

	/**
	 * A URL as a message may name it: its scheme, host and port, never the
	 * userinfo, path or query, any of which may carry a credential
	 * (ERRORS.md). Null when {@code url} names no host.
	 */
	public static String origin(String url) {
		if (url == null) return null;
		try {
			java.net.URI uri = new java.net.URI(url.trim());
			if (uri.getScheme() == null || uri.getHost() == null) return null;
			String origin = uri.getScheme().toLowerCase(java.util.Locale.ROOT) + "://" + uri.getHost();
			return (uri.getPort() >= 0) ? origin + ":" + uri.getPort() : origin;
		} catch (java.net.URISyntaxException e) {
			return null;
		}
	}

	/**
	 * Whether a failure is one its caller can cause or act on: a Covia
	 * exception carrying its reason that is not the venue's own failure,
	 * looking through async wrappers. A reported fault, the venue's data
	 * failing its integrity check ({@link CoviaException#isVenueFailure}), or
	 * anything not yet reported, is not.
	 */
	public static boolean isExpectedFailure(Throwable t) {
		return CoviaException.reasonOf(t) != null && !CoviaException.isVenueFailure(t);
	}

	/**
	 * Render bounded, single-line detail suitable for a Job error. This is
	 * intentionally cheap: external response bodies and exception text must not
	 * turn a useful diagnostic into an unbounded prompt payload.
	 */
	protected static String conciseDetail(Object value, int maxChars) {
		if (value == null) return "no detail";
		String text = String.valueOf(value).trim();
		if (text.isEmpty()) return "no detail";
		if (text.length() > maxChars) text = text.substring(0, maxChars) + "…";
		return text.replace('\r', ' ').replace('\n', ' ');
	}

    /**
     * Handles a message delivered to a running job.
     * Override this method in adapters that support multi-turn interactions.
     * Default implementation does nothing. An exception propagates to the
     * deliverer, so an adapter that cannot take the message must throw rather
     * than drop it.
     *
     * @param job The job receiving the message
     * @param messageRecord The message record (contains "message", "source", "ts", "id" fields)
     */
    public void handleMessage(Job job, AMap<AString, ACell> messageRecord) {
    	// Default: no-op.
    }

    /**
     * Refuses, by throwing, a message {@code ctx} sends to {@code job} that
     * this adapter may not take from it, beyond the {@code job/message} its
     * sender needs. Default: nothing more. An adapter whose jobs speak to
     * something with rules of its own, as an agent's do, asks them here.
     */
    public void requireMayMessage(Job job, RequestContext ctx) {
    	// Default: job/message is all a message needs.
    }

    /**
     * Returns true if this adapter supports multi-turn message handling.
     * @return true if handleMessage() is implemented
     */
    public boolean supportsMultiTurn() {
    	return false;
    }

}
