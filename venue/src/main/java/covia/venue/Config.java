package covia.venue;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.venue.api.CardSkills;

/**
 * Venue configuration instance wrapping an immutable config map.
 *
 * <p>Each {@link Engine} owns a Config instance that provides typed access
 * to venue configuration values. Static key constants are retained for
 * direct use with CVM data structures.
 *
 * <p><b>SECURITY NOTE:</b> {@code Strings.intern()} should ONLY be used for static
 * compile-time constants as shown here. Never intern externally-obtained or user-provided
 * strings, as this could lead to memory exhaustion (DoS) since interned strings are
 * permanently cached. For dynamic strings, use {@code Strings.create()} instead.
 */
public class Config {

	private static final Logger log = LoggerFactory.getLogger(Config.class);

	// ========== Top-level config keys ==========

	/** Key for venues array */
	public static final AString VENUES = Strings.intern("venues");

	/** Key for Convex peer configuration */
	public static final AString CONVEX = Strings.intern("convex");

	/**
	 * Reject unknown core configuration fields instead of warning about them.
	 * Known fields are type/range checked regardless of this setting.
	 */
	public static final AString STRICT_CONFIG = Strings.intern("strictConfig");

	// ========== Lattice store config keys ==========

	/**
	 * Key for lattice store path.
	 * <ul>
	 *   <li>{@code "temp"} (default) — temporary store, deleted on exit</li>
	 *   <li>{@code "memory"} — in-memory only, no persistence</li>
	 *   <li>File path — persistent Etch store at that location</li>
	 * </ul>
	 */
	public static final AString STORE = Strings.intern("store");

	/**
	 * Key for the venue identity seed (Ed25519, 32 bytes): hex, or read from
	 * {@code {"env": name}} or {@code {"file": path}} (see {@link #resolveKeySource}).
	 */
	public static final AString SEED = Strings.intern("seed");

	/** A key source naming the environment variable that holds the key as hex. */
	private static final AString KEY_ENV = Strings.intern("env");
	/** A key source naming the file that holds the key as hex. */
	private static final AString KEY_FILE = Strings.intern("file");

	/** What a key source ({@code seed}, {@code etch.key}) must be. */
	public static final String KEY_SOURCE_SHAPE = "must be a 32-byte hex string, {\"env\": name} or {\"file\": path}";
	/** A key source names an environment variable that is not set: the variable. */
	public static final String KEY_SOURCE_ENV_UNSET = "environment variable %s is not set";
	/** A key source names a file that cannot be read: the file, then why. */
	public static final String KEY_SOURCE_FILE_UNREADABLE = "cannot read key file %s: %s";
	/** A key source whose value is not 32 bytes of hex. */
	public static final String KEY_SOURCE_SIZE = "must resolve to exactly 32 bytes of hex";

	/**
	 * Key for the venue identity keystore block (#208): a PKCS12 keystore in the
	 * Convex format, so venue keys can be managed with the Convex CLI
	 * ({@code convex key generate} etc.). Fields:
	 * <ul>
	 *   <li>{@code path} — keystore file; default {@code ~/.convex/keystore.pfx}
	 *       (env {@code CONVEX_KEYSTORE} fills absence)</li>
	 *   <li>{@code alias} — key entry alias, required (Convex convention: the
	 *       hex public key)</li>
	 *   <li>{@code storepass} — keystore integrity password
	 *       (env {@code CONVEX_KEYSTORE_PASSWORD} fills absence)</li>
	 *   <li>{@code keypass} — key entry password
	 *       (env {@code CONVEX_KEY_PASSWORD} fills absence)</li>
	 * </ul>
	 */
	public static final AString KEYSTORE = Strings.intern("keystore");

	// ========== Venue config keys ==========

	/** Key for venue name */
	public static final AString NAME = Strings.intern("name");

	/** Key for venue DID */
	public static final AString DID = Strings.intern("did");

	/** Key for venue hostname */
	public static final AString HOSTNAME = Strings.intern("hostname");

	/**
	 * Root-page policy. The value is an object containing exactly one of:
	 * {@code {"redirect": "https://operator.example"}} or
	 * {@code {"file": "public/index.html"}}.
	 */
	public static final AString ROOT_PAGE = Strings.intern("rootPage");
	public static final AString REDIRECT = Strings.intern("redirect");

	/** Key for the venue default LLM operation used for new agents. */
	public static final AString DEFAULT_LLM_OPERATION = Strings.intern("defaultLlmOperation");

	/** Key for the venue default agent transition operation used for new agents. */
	public static final AString DEFAULT_TRANSITION_OP = Strings.intern("defaultTransitionOp");

	/** Key for the venue default tool-call iteration limit per agent transition. */
	public static final AString MAX_TOOL_ITERATIONS = Strings.intern("maxToolIterations");

	/** The limit when neither the venue nor the agent sets {@link #MAX_TOOL_ITERATIONS}. */
	public static final int DEFAULT_MAX_TOOL_ITERATIONS = 100;

	/** The venue's time zone ({@link #getTimeZone}). */
	public static final AString TIMEZONE = Fields.TIMEZONE;

	/** Key for venue port */
	public static final AString PORT = Strings.intern("port");

	/**
	 * Key for the HTTP connector's bind address (network interface to listen
	 * on). Distinct from {@link #HOSTNAME}, which is the venue's advertised
	 * public host. Without this or {@link #BIND_ADDRESSES} the connector
	 * binds all interfaces. Set to {@code "127.0.0.1"} to restrict to loopback.
	 */
	public static final AString BIND_ADDRESS = Strings.intern("bindAddress");
	/** Exact listener addresses, as an alternative to the single bindAddress. */
	public static final AString BIND_ADDRESSES = Strings.intern("bindAddresses");
	/** Reverse proxies whose {@code X-Forwarded-For} names the client: IP literals, CIDR ranges, {@code "loopback"}. */
	public static final AString TRUSTED_PROXIES = Strings.intern("trustedProxies");

	/** Key for the rate-limiting config block ({@code enabled}, {@code rps},
	 *  {@code burst}, {@code blockMs} and the authentication throttle's keys). */
	public static final AString RATE_LIMIT = Strings.intern("rateLimit");
	/** Removed option under {@code rateLimit}, recognised only to warn that it is ignored. */
	public static final AString MAX_CONCURRENT_JOBS_PER_USER = Strings.intern("maxConcurrentJobsPerUser");
	/** The warning logged when a config still sets {@code rateLimit.maxConcurrentJobsPerUser}. */
	public static final String JOB_CAP_REMOVED =
		"rateLimit.maxConcurrentJobsPerUser no longer has any effect and is ignored: the venue sets no limit on a user's jobs";

	/** Key for the grid scheduler config block ({@code trackJobs},
	 *  {@code forceTrackJobs}, {@code maxConcurrency}). See
	 *  {@code venue/docs/GRID_SCHEDULER.md}. */
	public static final AString SCHEDULER = Strings.intern("scheduler");
	public static final AString SHUTDOWN = Strings.intern("shutdown");
	/** Per-venue logging of normal operational events: {@code {audit, access, jobs}}, all off by default (covia#538, covia#754). */
	public static final AString LOGGING = Strings.intern("logging");
	public static final AString AUDIT = Strings.intern("audit");
	public static final AString ACCESS = Strings.intern("access");
	public static final AString JOB_LOGGING = Strings.intern("jobs");
	/** Process-level logging controls at the server-document root: {@code log-config-file}, {@code log-format}. */
	public static final AString OPERATIONS = Strings.intern("operations");
	public static final AString LOG_CONFIG_FILE = Strings.intern("log-config-file");
	public static final AString LOG_FORMAT = Strings.intern("log-format");
	public static final AString GRACE_MS = Strings.intern("graceMs");

	/** Scheduler block: default for a scheduled event that did not say whether
	 *  its fires should be durable Jobs. */
	public static final AString TRACK_JOBS = Strings.intern("trackJobs");

	/** Scheduler block: operator override — every scheduled fire is a durable
	 *  Job, whatever the event asked for. */
	public static final AString FORCE_TRACK_JOBS = Strings.intern("forceTrackJobs");

	/** Scheduler block: how many due events a venue starts at once. */
	public static final AString MAX_CONCURRENCY = Fields.MAX_CONCURRENCY;

	/** Scheduled events a venue starts at once when {@code scheduler.maxConcurrency} is absent. */
	public static final int DEFAULT_SCHEDULER_MAX_CONCURRENCY = 2;

	/** Key for the HTTP connector's accept-queue (backlog) size */
	public static final AString ACCEPT_QUEUE_SIZE = Strings.intern("acceptQueueSize");

	/**
	 * Default accept-queue (backlog) depth. The JDK/Jetty default of 50 is too
	 * shallow for bursty connection load: when the queue overflows the OS
	 * refuses new connections (a RST → {@code ConnectException} on Windows)
	 * instead of queuing them. 1024 absorbs the bursts.
	 */
	public static final int DEFAULT_ACCEPT_QUEUE_SIZE = 1024;

	/** Key for the HTTP connector's NIO selector-thread count */
	public static final AString HTTP_SELECTORS = Strings.intern("httpSelectors");

	/** Key for the HTTP connector's acceptor-thread count */
	public static final AString HTTP_ACCEPTORS = Strings.intern("httpAcceptors");

	/**
	 * Default NIO selector threads per connector. Jetty's own default is
	 * {@code cores/2} — appropriate for a dedicated server that handles requests
	 * on its connector thread pool, but wrong for Covia: request handlers run on
	 * virtual threads ({@code useVirtualThreads=true}), so the selectors only pump
	 * non-blocking I/O and a couple suffice. The default mattered most when many
	 * venues run in one JVM (tests): {@code cores/2} each meant N×(cores/2) selector
	 * platform threads — e.g. 16 venues × 16 on a 32-core box = 256 threads fighting
	 * for 32 cores, starving the connectors. A small fixed count keeps the thread
	 * footprint flat in venue count. Operators with a single high-traffic venue can
	 * raise it.
	 */
	public static final int DEFAULT_HTTP_SELECTORS = 2;

	/** Default acceptor threads per connector — one is plenty with a deep accept
	 *  queue ({@link #DEFAULT_ACCEPT_QUEUE_SIZE}). */
	public static final int DEFAULT_HTTP_ACCEPTORS = 1;

	/** Key for MCP configuration */
	public static final AString MCP = Strings.intern("mcp");

	/** Key for A2A configuration */
	public static final AString A2A = Strings.intern("a2a");

	/** Key for adapters configuration */
	public static final AString ADAPTERS = Strings.intern("adapters");

	/** Key for venue modules — external adapter jars loaded at boot (see {@link Modules}) */
	public static final AString MODULES = Strings.intern("modules");

	/** Key for the runtime module lifecycle policy block
	 *  ({@code enabled}, {@code dir}, {@code anyPath}). */
	public static final AString DYNAMIC_MODULES = Strings.intern("dynamicModules");
	/** Default staging directory for runtime-loadable module jars. */
	public static final String DEFAULT_MODULES_DIR = "modules";

	/** User admission and registration configuration block. */
	public static final AString USERS = Strings.intern("users");
	public static final AString BOOTSTRAP = Strings.intern("bootstrap");

	/** Whether an authenticated, previously unknown DID is registered on first use. */
	public static final AString AUTO_CREATE = Strings.intern("autoCreate");

	/**
	 * Returns the configuration block for a named adapter from the top-level
	 * {@code adapters} section, or an empty map when absent. Example venue
	 * config: {@code {"adapters": {"agent": {"sessionDelete": false}}}} —
	 * {@code getAdapterConfig("agent")} returns {@code {"sessionDelete": false}}.
	 * The reserved key {@code enabled: false} parks a non-kernel adapter as
	 * disabled at boot (see {@link Engine#registerAdapter}).
	 *
	 * <p>This is the <em>static</em> configuration. Adapters should read their
	 * effective configuration via {@link Engine#adapterConfig(String)}, which
	 * overlays runtime reconfiguration on top of this.</p>
	 *
	 * @param name The adapter name (as returned by {@code AAdapter.getName()})
	 * @return The adapter's config map, empty if not configured
	 */
	@SuppressWarnings("unchecked")
	public AMap<AString, ACell> getAdapterConfig(String name) {
		ACell adapters = config.get(ADAPTERS);
		if (adapters instanceof AMap) {
			ACell v = ((AMap<AString, ACell>) adapters).get(Strings.create(name));
			if (v instanceof AMap) return (AMap<AString, ACell>) v;
		}
		return Maps.empty();
	}

	// ========== Storage config keys ==========

	/** Key for storage configuration section */
	public static final AString STORAGE = Strings.intern("storage");

	/** Key for storage content type */
	public static final AString CONTENT = Strings.intern("content");

	/** Key for storage path (for file/dlfs storage) */
	public static final AString PATH = Strings.intern("path");

	/** Key for maximum content upload size in bytes (default 100MB) */
	public static final AString MAX_CONTENT_SIZE = Strings.intern("maxContentSize");

	/** Default maximum content upload size in bytes (100MB) */
	public static final long DEFAULT_MAX_CONTENT_SIZE = 100 * 1024 * 1024;

	// ========== Storage type values ==========

	/** Storage type: lattice (CRDT-backed, default) */
	public static final AString STORAGE_TYPE_LATTICE = Strings.intern("lattice");

	/** Storage type: memory (in-memory, non-persistent) */
	public static final AString STORAGE_TYPE_MEMORY = Strings.intern("memory");

	/** Storage type: file (filesystem-based) */
	public static final AString STORAGE_TYPE_FILE = Strings.intern("file");

	/** Storage type: dlfs (DLFS lattice-backed filesystem) */
	public static final AString STORAGE_TYPE_DLFS = Strings.intern("dlfs");

	// ========== Auth config keys ==========

	/** Key for auth configuration section */
	public static final AString AUTH = Strings.intern("auth");

	/** Key for JWT token expiry in seconds (default 86400 = 24 hours) */
	public static final AString TOKEN_EXPIRY = Strings.intern("tokenExpiry");

	/** Key for public (anonymous) access configuration */
	public static final AString PUBLIC = Strings.intern("public");

	/** Key for the public caller's capability grant scope, under {@code auth.public}.
	 *  Absent → secure default (read-only); {@code "unrestricted"} → no scope
	 *  (legacy permissive behaviour); an explicit cap array → that scope. */
	public static final AString CAPS = Strings.intern("caps");

	/** The value of {@code caps} that sets no scope at all: {@code auth.public.caps}
	 *  for anonymous callers, and an agent's {@code config.caps}, which only an
	 *  explicit {@code "unrestricted"} leaves unbounded. */
	public static final AString UNRESTRICTED = covia.lattice.Caps.UNRESTRICTED;

	/** Obsolete option recognised only to report its required migration. */
	public static final AString AUDIENCE = Strings.intern("audience");
	/** The migration reported for {@code auth.audience}. */
	public static final String AUDIENCE_REPLACED =
		"replace with auth.requireAud (true by default; false accepts a bearer without aud)";
	/** Whether a bearer credential must name this venue in {@code aud} ({@code auth.requireAud}, default true). */
	public static final AString REQUIRE_AUD = Strings.intern("requireAud");
	/** Whether a bearer credential must carry an expiry ({@code auth.requireExp}, default true). */
	public static final AString REQUIRE_EXP = Strings.intern("requireExp");
	/** Whether an authenticated connection to another venue must prove its DID first
	 *  ({@code auth.requireVenueProof}, default true). */
	public static final AString REQUIRE_VENUE_PROOF = Strings.intern("requireVenueProof");
	/** Obsolete option recognised only to report its required migration. */
	public static final AString LOGIN_REDIRECT_ORIGINS = Strings.intern("loginRedirectOrigins");
	/** Exact frontend destinations for single-use login handoff codes. */
	public static final AString LOGIN_REDIRECT_URIS = Strings.intern("loginRedirectUris");
	/** Optional cap, in seconds, on how far ahead a bearer credential may expire ({@code auth.maxTokenLifetime}). */
	public static final AString MAX_TOKEN_LIFETIME = Strings.intern("maxTokenLifetime");

	/** Key for additional accepted JWT audiences, under {@code auth}: an array of
	 *  strings (e.g. a {@code did:key} form alongside the canonical DID). The
	 *  venue's own DID(s) are always accepted; this extends the allowlist. */
	public static final AString ACCEPTED_AUDIENCES = Strings.intern("acceptedAudiences");

	// ========== OAuth config keys (nested under auth) ==========

	/** Key for OAuth providers configuration section */
	public static final AString OAUTH = Strings.intern("oauth");

	/** Key for provider client ID */
	public static final AString CLIENT_ID = Strings.intern("clientId");

	/** Key for provider client secret */
	public static final AString CLIENT_SECRET = Strings.intern("clientSecret");

	/** Key for base URL override (if not set, derived from hostname + port) */
	public static final AString BASE_URL = Strings.intern("baseUrl");

	// ========== DLFS config keys ==========

	/** Key for DLFS WebDAV configuration section */
	public static final AString WEBDAV = Strings.intern("webdav");
	/** Where the DLFS WebDAV mount lives under the base URL when enabled. Tracks
	 *  the canonical mount path {@code convex.dlfs.DLFSWebDAV} serves, exposed for
	 *  embedders in Convex 0.8.13 (Convex-Dev/convex#699), so the advertised URL
	 *  cannot drift from where DLFS actually mounts. */
	public static final String WEBDAV_PATH = convex.dlfs.DLFSWebDAV.MOUNT_PATH;

	// ========== File adapter config keys ==========

	/** Key for FileAdapter configuration section */
	public static final AString FILE = Strings.intern("file");

	/** Key for FileAdapter named-roots map (root name -&gt; absolute path string). */
	public static final AString ROOTS = Strings.intern("roots");

	/** Key for per-root read-only flag (boolean). */
	public static final AString READ_ONLY = Strings.intern("readOnly");

	// ========== Server config keys ==========

	/** Key for CORS allowed origins. Accepts a string, vector of strings, or
	 * {@code false}; default is {@code "loopback"}, {@link #COVIA_APP_ORIGINS} and
	 * the origin of {@code baseUrl} for a local venue (loopback bind, no {@code trustedProxies}) and {@code "*"}
	 * otherwise. The {@code "loopback"} sentinel matches literal
	 * localhost/127.0.0.1/::1 origins on any port. */
	public static final AString CORS_ORIGINS = Strings.intern("corsOrigins");

	/**
	 * The origins of Covia's hosted apps, allowed by a local venue's default
	 * {@code corsOrigins} so that a person can use their own venue from them:
	 * the production app and the preview app that QA and test use. Each is
	 * named exactly, never by a {@code covia.ai} wildcard, since other
	 * covia.ai hosts serve content their users upload.
	 */
	public static final List<String> COVIA_APP_ORIGINS = List.of(
		"https://app.covia.ai", "https://preview.covia.ai");

	/** Key for the host names the venue answers to ({@code Host} header):
	 * an array of names, or {@code "*"} to answer any. Checked by default on a
	 * local venue (loopback bind, no trustedProxies), against DNS rebinding
	 * (security#60). */
	public static final AString ALLOWED_HOSTS = Strings.intern("allowedHosts");

	/** Key for the Private Network Access opt-in (default: false). */
	public static final AString ALLOW_PRIVATE_NETWORK = Strings.intern("allowPrivateNetwork");
	/** Browser hardening headers on every response (nosniff, no referrer, no framing of HTML); default {@code true}. */
	public static final AString SECURITY_HEADERS = Strings.intern("securityHeaders");
	public static final AString ENABLE_PRIVATE_JOBS = Strings.intern("enablePrivateJobs");
	/** Force durable records for read-only run/internal invocations. */
	public static final AString RECORD_READ_ONLY_OPERATIONS = Strings.intern("recordReadOnlyOperations");
	/** Venue default for recording agents' tool calls from the start. */
	public static final AString RECORD_TOOL_CALLS = Strings.intern("recordToolCalls");

	// ========== MCP config keys ==========

	/** Key for MCP enabled flag */
	public static final AString ENABLED = Strings.intern("enabled");

	/** Key for an explicit authentication requirement. */
	public static final AString REQUIRED = Strings.intern("required");

	/** Key for an allowlist of authenticated caller DIDs. */
	public static final AString ALLOWED_DIDS = Strings.intern("allowedDids");

	/**
	 * Key for the "Fix MCP Strings" workaround flag (top-level, default true).
	 * Some MCP clients serialise nested object/array arguments as JSON strings
	 * instead of the structured types declared in the tool schema. When true,
	 * the venue re-parses such string values into their declared shape at the
	 * MCP boundary — only for arguments whose schema admits nothing but an
	 * object or array. Operation inputs themselves are never coerced: a Covia
	 * operation may take any JSON value, so a string reaching one is a valid
	 * input. Set to false to disable the workaround.
	 */
	public static final AString FIX_MCP_STRINGS = Strings.intern("fixMcpStrings");

	/** Key for the operator's output-schema validation mode (off/warn/strict). */
	public static final AString OUTPUT_VALIDATION = Strings.intern("outputValidation");

	/**
	 * Key for the per-venue secrets bootstrap map.
	 *
	 * <p>Structure is {@code {<userKey>: {<name>: <value>, ...}, ...}} where
	 * {@code userKey} is one of:</p>
	 * <ul>
	 *   <li>{@code "venue"} — resolves to the venue's own DID (intended for
	 *       venue-internal operations and self-issued requests).</li>
	 *   <li>{@code "public"} — resolves to {@code <venueDID>:public} (the
	 *       default identity for unauthenticated callers).</li>
	 *   <li>A literal DID string (e.g. {@code "did:key:z…"}) — assigned
	 *       verbatim to that user's secret store.</li>
	 * </ul>
	 *
	 * <p>Bootstrap runs at server start and overwrites any existing values
	 * for the listed names — config is the source of truth at launch. Names
	 * not listed in config are left untouched.</p>
	 *
	 * <p><b>Never commit production secrets here.</b> Intended for personal
	 * dev configs in gitignored locations (e.g. {@code dev/local.json}).</p>
	 */
	public static final AString SECRETS = Strings.intern("secrets");

	// ========== Instance fields ==========

	private final AMap<AString, ACell> config;
	private final Bindings bindings;

	private static final Set<String> KNOWN_FIELDS = Set.of(
		"name", "description", "did", "hostname", "rootPage",
		"defaultLlmOperation", "defaultTransitionOp", "maxToolIterations",
		"port", "bindAddress", "bindAddresses", "trustedProxies", "baseUrl", "rateLimit", "acceptQueueSize",
		"httpSelectors", "httpAcceptors", "mcp", "a2a", "adapters",
		"modules", "dynamicModules", "users", "store", "seed", "keystore", "storage", "etch",
		"maxContentSize", "auth", "webdav", "file", "corsOrigins", "allowedHosts",
		"allowPrivateNetwork", "securityHeaders", "enablePrivateJobs", "recordReadOnlyOperations",
		"recordToolCalls", "fixMcpStrings",
		"outputValidation", "secrets", "strictAssets", "strictConfig", "scheduler",
		"shutdown", "logging", "tray", "timezone");

	/**
	 * Create a Config wrapping the given venue config map.
	 * @param config Venue config map, or null for empty defaults
	 */
	public Config(AMap<AString, ACell> config) {
		this.config = (config == null) ? Maps.empty() : config;
		bindings = readBindings();
		validate();
	}

	/**
	 * Validates the standalone server document and returns its venue maps.
	 * A server-level {@code strictConfig: true} is inherited by venues that do
	 * not set their own value.
	 *
	 * @param serverConfig complete config document containing {@code venues}
	 * @return validated venue config maps
	 */
	@SuppressWarnings("unchecked")
	public static List<AMap<AString, ACell>> validateServerConfig(
			AMap<AString, ACell> serverConfig) {
		if (serverConfig == null) {
			throw malformed("server", "must be an object");
		}
		boolean strict = optionalBoolean(
			serverConfig, STRICT_CONFIG, "strictConfig", false);
		validateUnknownFields(serverConfig,
			Set.of("venues", "convex", "operations", "strictConfig"),
			"server", strict);
		optionalMap(serverConfig, CONVEX, "convex");
		validateOperations(serverConfig, strict);

		ACell rawVenues = serverConfig.get(VENUES);
		if (!(rawVenues instanceof AVector<?> venues) || venues.count() == 0) {
			throw malformed("venues", "must be a non-empty array of venue objects");
		}
		ArrayList<AMap<AString, ACell>> result = new ArrayList<>();
		for (long i = 0; i < venues.count(); i++) {
			ACell entry = venues.get(i);
			if (!(entry instanceof AMap<?, ?>)) {
				throw malformed("venues[" + i + "]", "must be an object");
			}
			AMap<AString, ACell> venue = (AMap<AString, ACell>) entry;
			if (strict && venue.get(STRICT_CONFIG) == null) {
				venue = venue.assoc(STRICT_CONFIG, CVMBool.TRUE);
			}
			result.add(venue);
		}
		return List.copyOf(result);
	}

	/**
	 * Validates every core field eagerly. Unknown fields remain compatible by
	 * default: they produce an operator warning because modules and future Covia
	 * versions may introduce fields this runtime does not understand. Setting
	 * {@code strictConfig: true} upgrades those warnings to a startup failure.
	 */
	private void validate() {
		boolean strict = optionalBoolean(config, STRICT_CONFIG, "strictConfig", false);
		validateUnknownFields(config, KNOWN_FIELDS, "venue", strict);

		optionalString(config, NAME, "name");
		optionalString(config, Strings.intern("description"), "description");
		optionalString(config, DID, "did");
		validateDeclaredDID();
		optionalString(config, HOSTNAME, "hostname");
		optionalString(config, DEFAULT_LLM_OPERATION, "defaultLlmOperation");
		optionalString(config, DEFAULT_TRANSITION_OP, "defaultTransitionOp");
		optionalString(config, TIMEZONE, "timezone");
		if (config.get(TIMEZONE) != null && TimeZones.parse(config.get(TIMEZONE)) == null) {
			throw malformed("timezone", TimeZones.problem(config.get(TIMEZONE)));
		}
		optionalString(config, STORE, "store");
		validateEtch();
		getSeed();

		optionalLong(config, MAX_TOOL_ITERATIONS, "maxToolIterations", 1, Integer.MAX_VALUE);
		optionalLong(config, PORT, "port", 0, 65_535);
		optionalLong(config, ACCEPT_QUEUE_SIZE, "acceptQueueSize", 1, Integer.MAX_VALUE);
		optionalLong(config, HTTP_SELECTORS, "httpSelectors", 1, Integer.MAX_VALUE);
		optionalLong(config, HTTP_ACCEPTORS, "httpAcceptors", 0, Integer.MAX_VALUE);
		optionalLong(config, MAX_CONTENT_SIZE, "maxContentSize", 1, Long.MAX_VALUE);

		optionalBoolean(config, STRICT_ASSETS, "strictAssets", true);
		optionalBoolean(config, FIX_MCP_STRINGS, "fixMcpStrings", true);
		optionalBoolean(config, ALLOW_PRIVATE_NETWORK, "allowPrivateNetwork", false);
		optionalBoolean(config, SECURITY_HEADERS, "securityHeaders", true);
		validateTrustedProxies();
		optionalBoolean(config, ENABLE_PRIVATE_JOBS, "enablePrivateJobs", false);
		optionalBoolean(config, RECORD_READ_ONLY_OPERATIONS, "recordReadOnlyOperations", false);
		optionalBoolean(config, RECORD_TOOL_CALLS, "recordToolCalls", false);
		optionalBoolean(config, TRAY, "tray", true);

		validateBaseUrl();
		validateRootPage(strict);
		validateRateLimit(strict);
		validateScheduler(strict);
		validateShutdown(strict);
		validateLogging(strict);
		validateKeystore(strict);
		validateStorage(strict);
		validateWebDav(strict);
		validateFile(strict);
		validateAuth(strict);
		validateUsers(strict);
		validateMcp(strict);
		validateA2a(strict);
		validateMapField(ADAPTERS, "adapters");
		validateMapField(SECRETS, "secrets");
		validateModules(strict);
		validateDynamicModules(strict);

		// Reuse the canonical parser so malformed CORS never silently widens.
		getCorsPolicy();
		getHostPolicy();

		AString outputValidation = optionalString(
			config, OUTPUT_VALIDATION, "outputValidation");
		if (outputValidation != null
				&& !Set.of("off", "warn", "strict").contains(outputValidation.toString())) {
			throw malformed("outputValidation", "must be one of off, warn, strict");
		}
	}

	private void validateBaseUrl() {
		AString raw = optionalString(config, BASE_URL, "baseUrl");
		if (raw == null) return;
		try {
			URI uri = new URI(raw.toString());
			if (!uri.isAbsolute()
				|| (!"http".equalsIgnoreCase(uri.getScheme())
					&& !"https".equalsIgnoreCase(uri.getScheme()))
				|| uri.getHost() == null || uri.getRawFragment() != null
				|| uri.getRawQuery() != null) {
				throw malformed("baseUrl", "must be an absolute HTTP(S) origin or base path");
			}
		} catch (URISyntaxException e) {
			throw malformed("baseUrl", "must be a valid absolute HTTP(S) URL");
		}
	}

	private void validateRootPage(boolean strict) {
		AMap<AString, ACell> root = optionalMap(config, ROOT_PAGE, "rootPage");
		if (root == null) return;
		validateUnknownFields(root, Set.of("redirect", "file"), "rootPage", strict);
		AString redirect = optionalString(root, REDIRECT, "rootPage.redirect");
		AString file = optionalString(root, FILE, "rootPage.file");
		if ((redirect == null) == (file == null)) {
			throw malformed("rootPage", "must contain exactly one of redirect or file");
		}
		if (redirect != null) validateRedirect(redirect.toString());
		if (file != null) validateRootFile(file.toString());
	}

	private static void validateRedirect(String target) {
		if (target.isBlank() || target.indexOf('\r') >= 0 || target.indexOf('\n') >= 0) {
			throw malformed("rootPage.redirect", "must be a non-empty URL or absolute path");
		}
		if (target.startsWith("/") && !target.startsWith("//")) {
			if ("/".equals(target)) {
				throw malformed("rootPage.redirect", "must not redirect / to itself");
			}
			return;
		}
		try {
			URI uri = new URI(target);
			if (!uri.isAbsolute() || uri.getHost() == null
				|| (!"http".equalsIgnoreCase(uri.getScheme())
					&& !"https".equalsIgnoreCase(uri.getScheme()))) {
				throw malformed("rootPage.redirect",
					"must be an absolute HTTP(S) URL or a path beginning with /");
			}
		} catch (URISyntaxException e) {
			throw malformed("rootPage.redirect",
				"must be a valid absolute HTTP(S) URL or absolute path");
		}
	}

	private static void validateRootFile(String configuredPath) {
		if (configuredPath.isBlank()) {
			throw malformed("rootPage.file", "must not be empty");
		}
		try {
			Path path = Path.of(configuredPath);
			if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
				throw malformed("rootPage.file",
					"must name a readable regular file: " + path.toAbsolutePath());
			}
		} catch (InvalidPathException e) {
			throw malformed("rootPage.file", "is not a valid filesystem path");
		}
	}

	private void validateRateLimit(boolean strict) {
		AMap<AString, ACell> rate = optionalMap(config, RATE_LIMIT, "rateLimit");
		if (rate == null) return;
		// The removed job cap's key is known, so strict configuration accepts it
		validateUnknownFields(rate,
			Set.of("enabled", "rps", "burst", "blockMs",
				"authFailuresPerMinute", "authFailureBurst", "authConcurrency",
				"maxConcurrentJobsPerUser"),
			"rateLimit", strict);
		if (rate.containsKey(MAX_CONCURRENT_JOBS_PER_USER)) log.warn(JOB_CAP_REMOVED);
		optionalBoolean(rate, ENABLED, "rateLimit.enabled", false);
		optionalLong(rate, Strings.intern("rps"), "rateLimit.rps", 1, Long.MAX_VALUE);
		optionalLong(rate, Strings.intern("burst"), "rateLimit.burst", 1, Long.MAX_VALUE);
		optionalLong(rate, Strings.intern("blockMs"), "rateLimit.blockMs", 0, Long.MAX_VALUE);
		optionalLong(rate, Strings.intern("authFailuresPerMinute"), "rateLimit.authFailuresPerMinute", 1, Long.MAX_VALUE);
		optionalLong(rate, Strings.intern("authFailureBurst"), "rateLimit.authFailureBurst", 1, Long.MAX_VALUE);
		optionalLong(rate, Strings.intern("authConcurrency"), "rateLimit.authConcurrency", 1, Integer.MAX_VALUE);
	}

	private void validateLogging(boolean strict) {
		AMap<AString, ACell> logging = optionalMap(config, LOGGING, "logging");
		if (logging == null) return;
		validateUnknownFields(logging, Set.of("audit", "access", "jobs"), "logging", strict);
		optionalBoolean(logging, AUDIT, "logging.audit", false);
		optionalBoolean(logging, ACCESS, "logging.access", false);
		optionalBoolean(logging, JOB_LOGGING, "logging.jobs", false);
	}

	/** The server document's {@code operations} block: process-wide controls shared by every venue it hosts. */
	private static void validateOperations(AMap<AString, ACell> serverConfig, boolean strict) {
		AMap<AString, ACell> ops = optionalMap(serverConfig, OPERATIONS, "operations");
		if (ops == null) return;
		validateUnknownFields(ops, Set.of("log-config-file", "log-format"), "operations", strict);
		optionalString(ops, LOG_CONFIG_FILE, "operations.log-config-file");
		AString format = optionalString(ops, LOG_FORMAT, "operations.log-format");
		if (format != null && !Set.of("text", "json").contains(format.toString())) {
			throw malformed("operations.log-format", "must be text or json");
		}
	}

	private boolean loggingFlag(AString key) {
		ACell v = RT.getIn(config, LOGGING, key);
		return v != null && RT.bool(v);
	}

	/**
	 * Whether this venue records its security audit trail ({@code logging.audit},
	 * default off): sign-ins and refusals, token issue, user and key
	 * administration, secret writes, GC, restart and adapter changes, on the
	 * {@code AUDIT} logger. Operators opt in to logging normal operational
	 * events; system-level logging (startup, warnings, errors) is unaffected.
	 */
	public boolean isAuditLogging() {
		return loggingFlag(AUDIT);
	}

	/** Whether this venue logs one line per HTTP request ({@code logging.access}, default off) on the {@code ACCESS} logger. */
	public boolean isAccessLogging() {
		return loggingFlag(ACCESS);
	}

	/** Whether this venue logs each status transition of a recorded Job ({@code logging.jobs}, default off) on the {@code JOBS} logger. */
	public boolean isJobLogging() {
		return loggingFlag(JOB_LOGGING);
	}

	private void validateTrustedProxies() {
		ACell raw = config.get(TRUSTED_PROXIES);
		if (raw == null) return;
		if (!(raw instanceof AVector<?>)) {
			throw new ConfigurationException("trustedProxies must be an array of IP literals, CIDR ranges or \"loopback\"");
		}
		getTrustedProxies();   // parses every entry; a bad one fails startup with its name
	}

	private void validateScheduler(boolean strict) {
		AMap<AString, ACell> sched = optionalMap(config, SCHEDULER, "scheduler");
		if (sched == null) return;
		validateUnknownFields(sched, Set.of("trackJobs", "forceTrackJobs", "maxConcurrency"), "scheduler", strict);
		optionalBoolean(sched, TRACK_JOBS, "scheduler.trackJobs", false);
		optionalBoolean(sched, FORCE_TRACK_JOBS, "scheduler.forceTrackJobs", false);
		optionalLong(sched, MAX_CONCURRENCY, "scheduler.maxConcurrency", 1, Integer.MAX_VALUE);
	}

	private void validateShutdown(boolean strict) {
		AMap<AString, ACell> shutdown = optionalMap(config, SHUTDOWN, "shutdown");
		if (shutdown == null) return;
		validateUnknownFields(shutdown, Set.of("graceMs"), "shutdown", strict);
		optionalLong(shutdown, GRACE_MS, "shutdown.graceMs", 0, Long.MAX_VALUE);
	}

	/** Default upper bound on the wait for in-flight jobs at shutdown ({@code shutdown.graceMs}). */
	public static final long DEFAULT_SHUTDOWN_GRACE_MS = 2000;

	/**
	 * How long {@code Engine.close()} lets in-flight jobs finish before their
	 * adapters are asked to suspend them ({@code shutdown.graceMs}). An upper
	 * bound: shutdown proceeds as soon as nothing is in flight. Default 2000;
	 * 0 suspends at once.
	 */
	public long getShutdownGraceMs() {
		AMap<AString, ACell> shutdown = RT.castMap(config.get(SHUTDOWN));
		if (shutdown == null) return DEFAULT_SHUTDOWN_GRACE_MS;
		CVMLong v = RT.ensureLong(shutdown.get(GRACE_MS));
		return (v != null) ? v.longValue() : DEFAULT_SHUTDOWN_GRACE_MS;
	}

	private void validateKeystore(boolean strict) {
		AMap<AString, ACell> keystore = optionalMap(config, KEYSTORE, "keystore");
		if (keystore == null) return;
		validateUnknownFields(keystore,
			Set.of("path", "alias", "storepass", "keypass"), "keystore", strict);
		for (String field : List.of("path", "alias", "storepass", "keypass")) {
			optionalString(keystore, Strings.intern(field), "keystore." + field);
		}
	}

	private void validateStorage(boolean strict) {
		AMap<AString, ACell> storage = optionalMap(config, STORAGE, "storage");
		if (storage == null) return;
		validateUnknownFields(storage, Set.of("content", "path"), "storage", strict);
		AString content = optionalString(storage, CONTENT, "storage.content");
		optionalString(storage, PATH, "storage.path");
		if (content != null && !Set.of("lattice", "memory", "file", "dlfs")
				.contains(content.toString())) {
			throw malformed("storage.content",
				"must be one of lattice, memory, file, dlfs");
		}
	}

	private void validateWebDav(boolean strict) {
		AMap<AString, ACell> webdav = optionalMap(config, WEBDAV, "webdav");
		if (webdav == null) return;
		validateUnknownFields(webdav, Set.of("enabled"), "webdav", strict);
		optionalBoolean(webdav, ENABLED, "webdav.enabled", false);
	}

	private void validateFile(boolean strict) {
		AMap<AString, ACell> file = optionalMap(config, FILE, "file");
		if (file == null) return;
		validateUnknownFields(file, Set.of("roots"), "file", strict);
		// File roots are intentionally extensible and are validated by FileAdapter.
		optionalMap(file, ROOTS, "file.roots");
	}

	private void validateAuth(boolean strict) {
		AMap<AString, ACell> auth = optionalMap(config, AUTH, "auth");
		if (auth == null) return;
		validateUnknownFields(auth,
			Set.of("tokenExpiry", "public", "audience", "acceptedAudiences", "oauth",
				"requireAud", "requireExp", "requireVenueProof", "venueProof", "maxTokenLifetime", "loginRedirectOrigins", "loginRedirectUris", "methods"),
			"auth", strict);
		covia.venue.auth.AuthMethods.validateConfig(auth);
		covia.venue.auth.VenueProofs.validateConfig(auth);
		optionalLong(auth, TOKEN_EXPIRY, "auth.tokenExpiry", 1, Long.MAX_VALUE);
		optionalBoolean(auth, REQUIRE_AUD, "auth.requireAud", true);
		optionalBoolean(auth, REQUIRE_EXP, "auth.requireExp", true);
		optionalBoolean(auth, REQUIRE_VENUE_PROOF, "auth.requireVenueProof", true);
		optionalLong(auth, MAX_TOKEN_LIFETIME, "auth.maxTokenLifetime", 1, Long.MAX_VALUE);

		if (auth.containsKey(AUDIENCE)) {
			throw malformed("auth.audience", AUDIENCE_REPLACED);
		}
		optionalStringVector(auth, ACCEPTED_AUDIENCES, "auth.acceptedAudiences");
		optionalStringVector(auth, LOGIN_REDIRECT_ORIGINS, "auth.loginRedirectOrigins");
		if (auth.containsKey(LOGIN_REDIRECT_ORIGINS)) {
			throw malformed("auth.loginRedirectOrigins", "replace with exact destinations in auth.loginRedirectUris");
		}
		optionalStringVector(auth, LOGIN_REDIRECT_URIS, "auth.loginRedirectUris");

		AMap<AString, ACell> publicConfig = optionalMap(auth, PUBLIC, "auth.public");
		if (publicConfig != null) {
			validateUnknownFields(publicConfig, Set.of("enabled", "caps"),
				"auth.public", strict);
			optionalBoolean(publicConfig, ENABLED, "auth.public.enabled", true);
			ACell caps = publicConfig.get(CAPS);
			if (caps != null && !(caps instanceof AString) && !(caps instanceof AVector)) {
				throw malformed("auth.public.caps",
					"must be \"unrestricted\" or an array of capabilities");
			}
			if (caps instanceof AString s && !UNRESTRICTED.equals(s)) {
				throw malformed("auth.public.caps",
					"the only supported string value is unrestricted");
			}
		}

		AMap<AString, ACell> oauth = optionalMap(auth, OAUTH, "auth.oauth");
		if (oauth != null) {
			validateUnknownFields(oauth, Set.of("google", "microsoft", "github"),
				"auth.oauth", strict);
			for (String provider : List.of("google", "microsoft", "github")) {
				AMap<AString, ACell> providerConfig = optionalMap(
					oauth, Strings.intern(provider), "auth.oauth." + provider);
				if (providerConfig == null) continue;
				validateUnknownFields(providerConfig, provider.equals("microsoft")
					? Set.of("clientId", "clientSecret", "tenantId") : Set.of("clientId", "clientSecret"),
					"auth.oauth." + provider, strict);
				AString clientId = optionalString(providerConfig, CLIENT_ID,
					"auth.oauth." + provider + ".clientId");
				AString clientSecret = optionalString(providerConfig, CLIENT_SECRET,
					"auth.oauth." + provider + ".clientSecret");
				if ((clientId == null) != (clientSecret == null)) {
					throw malformed("auth.oauth." + provider,
						"must provide both clientId and clientSecret");
				}
				if (provider.equals("microsoft") && clientId != null) {
					AString tenant = optionalString(providerConfig, Strings.intern("tenantId"), "auth.oauth.microsoft.tenantId");
					covia.venue.auth.OAuthConfig.microsoft(clientId.toString(), clientSecret.toString(),
						getBaseUrl(), tenant == null ? null : tenant.toString());
				}
			}
		}
	}

	private void validateUsers(boolean strict) {
		AMap<AString, ACell> users = optionalMap(config, USERS, "users");
		if (users == null) return;
		validateUnknownFields(users, Set.of("autoCreate", "bootstrap"), "users", strict);
		optionalBoolean(users, AUTO_CREATE, "users.autoCreate", false);
		optionalMap(users, BOOTSTRAP, "users.bootstrap");
	}

	private void validateMcp(boolean strict) {
		AMap<AString, ACell> mcp = optionalMap(config, MCP, "mcp");
		if (mcp == null) return;
		validateUnknownFields(mcp, Set.of(
			"enabled", "auth", "includeAdapters", "includePathPrefixes",
			"serverInfo", "servers", "toolCallTimeout", "anonymousToolCallTimeout",
			"keepAliveInterval", "maxConcurrentToolCalls", "outboundToolCallTimeout"), "mcp", strict);
		optionalLong(mcp, OUTBOUND_TOOL_CALL_TIMEOUT, "mcp.outboundToolCallTimeout", 1, MAX_OUTBOUND_TOOL_CALL_TIMEOUT);
		optionalBoolean(mcp, ENABLED, "mcp.enabled", true);
		optionalStringVector(mcp, Strings.intern("includeAdapters"),
			"mcp.includeAdapters");
		optionalStringVector(mcp, Strings.intern("includePathPrefixes"),
			"mcp.includePathPrefixes");
		optionalMap(mcp, Strings.intern("serverInfo"), "mcp.serverInfo");
		optionalMap(mcp, Strings.intern("servers"), "mcp.servers");
		AMap<AString, ACell> auth = optionalMap(mcp, AUTH, "mcp.auth");
		if (auth == null) return;
		validateUnknownFields(auth, Set.of("required", "allowedDids"), "mcp.auth", strict);
		optionalBoolean(auth, REQUIRED, "mcp.auth.required", false);
		optionalStringVector(auth, ALLOWED_DIDS, "mcp.auth.allowedDids");
		// Preserve the existing DID-shape validation, now at construction time.
		getMCPAllowedDids();
	}

	private void validateA2a(boolean strict) {
		AMap<AString, ACell> a2a = optionalMap(config, A2A, "a2a");
		if (a2a == null) return;
		validateUnknownFields(a2a, Set.of("defaultChatOp", "agentInfo"), "a2a", strict);
		optionalString(a2a, Strings.intern("defaultChatOp"), "a2a.defaultChatOp");
		AMap<AString, ACell> info = optionalMap(
			a2a, Strings.intern("agentInfo"), "a2a.agentInfo");
		if (info == null) return;
		validateUnknownFields(info,
			Set.of("name", "description", "version", "organization", "providerUrl", "skills"),
			"a2a.agentInfo", strict);
		for (String field :
			List.of("name", "description", "version", "organization", "providerUrl")) {
			optionalString(info, Strings.intern(field), "a2a.agentInfo." + field);
		}
		ACell skills = info.get(CardSkills.SKILLS);
		String problem = CardSkills.problem(skills);
		if (problem != null) {
			throw new ConfigurationException("Invalid configuration: a2a.agentInfo.skills" + problem);
		}
		if (skills != null) {
			AVector<AMap<AString, ACell>> entries = RT.ensureVector(skills);
			for (long i = 0; i < entries.count(); i++) {
				validateUnknownFields(entries.get(i), CardSkills.SKILL_FIELDS, "a2a.agentInfo.skills[" + i + "]", strict);
			}
		}
	}

	private void validateModules(boolean strict) {
		ACell raw = config.get(MODULES);
		if (raw == null) return;
		if (!(raw instanceof AVector<?> modules)) {
			throw malformed("modules", "must be an array");
		}
		for (long i = 0; i < modules.count(); i++) {
			ACell entry = modules.get(i);
			if (entry instanceof AString) continue;
			if (!(entry instanceof AMap<?, ?>)) {
				throw malformed("modules[" + i + "]",
					"must be a path string or an object");
			}
			@SuppressWarnings("unchecked")
			AMap<AString, ACell> module = (AMap<AString, ACell>) entry;
			validateUnknownFields(module, Set.of("path", "sha256"),
				"modules[" + i + "]", strict);
			if (optionalString(module, PATH, "modules[" + i + "].path") == null) {
				throw malformed("modules[" + i + "].path", "is required");
			}
			optionalString(module, Strings.intern("sha256"), "modules[" + i + "].sha256");
		}
	}

	private void validateDynamicModules(boolean strict) {
		AMap<AString, ACell> dyn = optionalMap(config, DYNAMIC_MODULES, "dynamicModules");
		if (dyn == null) return;
		validateUnknownFields(dyn, Set.of("enabled", "dir", "anyPath"), "dynamicModules", strict);
		optionalBoolean(dyn, ENABLED, "dynamicModules.enabled", false);
		AString dir = optionalString(dyn, Strings.intern("dir"), "dynamicModules.dir");
		if (dir != null && dir.isEmpty()) throw malformed("dynamicModules.dir", "must not be empty");
		optionalBoolean(dyn, Strings.intern("anyPath"), "dynamicModules.anyPath", false);
	}

	private void validateMapField(AString key, String path) {
		AMap<AString, ACell> map = optionalMap(config, key, path);
		if (map == null) return;
		for (var entry : map.entrySet()) {
			if (ADAPTERS.equals(key) && !(entry.getValue() instanceof AMap)) {
				throw malformed(path + "." + entry.getKey(), "must be an object");
			}
			if (SECRETS.equals(key) && !(entry.getValue() instanceof AMap)) {
				throw malformed(path + "." + entry.getKey(),
					"must be an object of secret names and values");
			}
		}
	}

	private static void validateUnknownFields(AMap<AString, ACell> map,
			Set<String> known, String path, boolean strict) {
		ArrayList<String> unknown = new ArrayList<>();
		for (var entry : map.entrySet()) {
			Object key = entry.getKey();
			String name = (key instanceof AString s) ? s.toString() : String.valueOf(key);
			if (!known.contains(name)) unknown.add(path + "." + name);
		}
		if (unknown.isEmpty()) return;
		String message = "Unknown configuration field" + (unknown.size() == 1 ? "" : "s")
			+ ": " + String.join(", ", unknown);
		if (strict) throw new ConfigurationException(message);
		log.warn("{} (ignored; set strictConfig=true to reject)", message);
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> optionalMap(AMap<AString, ACell> map,
			AString key, String path) {
		ACell value = map.get(key);
		if (value == null) return null;
		if (!(value instanceof AMap)) throw malformed(path, "must be an object");
		return (AMap<AString, ACell>) value;
	}

	private static AString optionalString(AMap<AString, ACell> map,
			AString key, String path) {
		ACell value = map.get(key);
		if (value == null) return null;
		if (!(value instanceof AString s)) throw malformed(path, "must be a string");
		return s;
	}

	private static boolean optionalBoolean(AMap<AString, ACell> map,
			AString key, String path, boolean defaultValue) {
		ACell value = map.get(key);
		if (value == null) return defaultValue;
		if (!(value instanceof CVMBool b)) throw malformed(path, "must be a boolean");
		return CVMBool.TRUE.equals(b);
	}

	private static long optionalLong(AMap<AString, ACell> map, AString key,
			String path, long minimum, long maximum) {
		ACell value = map.get(key);
		if (value == null) return minimum;
		if (!(value instanceof CVMLong number)) throw malformed(path, "must be an integer");
		long result = number.longValue();
		if (result < minimum || result > maximum) {
			throw malformed(path, "must be between " + minimum + " and " + maximum);
		}
		return result;
	}

	private static AVector<?> optionalStringVector(AMap<AString, ACell> map,
			AString key, String path) {
		ACell value = map.get(key);
		if (value == null) return null;
		if (!(value instanceof AVector<?> vector)) throw malformed(path, "must be an array");
		for (long i = 0; i < vector.count(); i++) {
			if (!(vector.get(i) instanceof AString)) {
				throw malformed(path + "[" + i + "]", "must be a string");
			}
		}
		return vector;
	}

	private static ConfigurationException malformed(String path, String requirement) {
		return new ConfigurationException("Invalid configuration field '" + path + "': "
			+ requirement);
	}

	/**
	 * Get the raw config map.
	 * @return Underlying config map (never null)
	 */
	public AMap<AString, ACell> getMap() {
		return config;
	}

	/** Whether unknown configuration fields are rejected rather than warned. */
	public boolean isStrictConfig() {
		return RT.bool(config.get(STRICT_CONFIG));
	}

	/** Resolved venue root-page policy, or null for the built-in Covia page. */
	public record RootPage(String redirect, Path file) {
		public boolean isRedirect() {
			return redirect != null;
		}
	}

	/**
	 * Returns the operator-owned root-page policy. A relative file path is
	 * resolved against the venue process working directory.
	 *
	 * @return redirect/file policy, or null to render Covia's built-in page
	 */
	public RootPage getRootPage() {
		AMap<AString, ACell> root = optionalMap(config, ROOT_PAGE, "rootPage");
		if (root == null) return null;
		AString redirect = optionalString(root, REDIRECT, "rootPage.redirect");
		if (redirect != null) return new RootPage(redirect.toString(), null);
		AString file = optionalString(root, FILE, "rootPage.file");
		return new RootPage(null, Path.of(file.toString()).toAbsolutePath().normalize());
	}

	// ========== Typed accessors ==========

	/**
	 * Get the venue name.
	 * @return Venue name, or null if not configured
	 */
	public AString getName() {
		return RT.ensureString(config.get(NAME));
	}

	/**
	 * Get the venue DID string from config.
	 * @return DID string, or null if not configured (Engine generates one from keypair)
	 */
	public AString getDID() {
		return RT.ensureString(config.get(DID));
	}

	/** Config key: whether this venue allows a desktop tray icon in its process (default true). */
	public static final AString TRAY = Strings.intern("tray");

	/**
	 * Whether this venue allows a system-tray icon, and so AWT, in its process.
	 * Default true. {@code "tray": false} on any venue keeps AWT out of the whole
	 * process: a crash in the JDK's native AWT code takes down every venue in it,
	 * so long-running or unattended venues should set it (see {@code Tray}).
	 *
	 * @return true if a tray icon may be installed
	 */
	public boolean isTrayEnabled() {
		ACell v = config.get(TRAY);
		return (v == null) || RT.bool(v);
	}

	/** Config key: whether broken adapter asset resources fail startup (default true). */
	public static final AString STRICT_ASSETS = Strings.intern("strictAssets");

	/**
	 * Whether a broken or missing adapter asset resource fails venue startup.
	 * Default true — a venue booting with silently missing ops is broken
	 * (same policy as {@code Engine.materialiseVOps}). Set
	 * {@code "strictAssets": false} to downgrade to warnings — intended for
	 * test/debug scaffolding only, never production.
	 *
	 * @return true if asset installation failures are fatal
	 */
	public boolean isStrictAssets() {
		ACell v = config.get(STRICT_ASSETS);
		return (v == null) || RT.bool(v);
	}

	/**
	 * Get the configured hostname.
	 * @return Hostname string, defaults to "localhost"
	 */
	public String getHostname() {
		AString hostname = RT.ensureString(config.get(HOSTNAME));
		return (hostname != null) ? hostname.toString() : "localhost";
	}

	/**
	 * The venue's did:web alias, derived from the configured {@code hostname}:
	 * {@code did:web:<hostname>} when the hostname is a genuine public domain,
	 * null otherwise (default/localhost, IP literals, host:port forms).
	 *
	 * <p>When {@code did} explicitly declares this value it is the venue's
	 * identity. Otherwise it is the DID document's discovery identity and the
	 * key-derived {@code did:key} remains the configured identity. Consumers
	 * always retain whichever DID the venue actually presents; they never
	 * re-bind through {@code alsoKnownAs}.</p>
	 *
	 * @return {@code did:web:<hostname>}, or null if the hostname is not public
	 */
	public AString getWebDID() {
		String host = getHostname();
		if (!isPublicHostname(host)) return null;
		return Strings.create("did:web:" + host);
	}

	/**
	 * Validates an operator-declared venue identity (covia#343): the {@code did}
	 * key takes the DID this venue presents as its identity. A {@code did:web}
	 * declaration must be the bare venue form naming the configured public
	 * hostname (so the identity resolves to this venue's DID document); a
	 * {@code did:key} declaration must carry a valid multikey — its match
	 * against the venue key pair is enforced at Engine construction, where the
	 * key is known (an explicit identity pin). Absent means the venue's
	 * key-derived did:key, unchanged.
	 */
	private void validateDeclaredDID() {
		AString did = RT.ensureString(config.get(DID));
		if (did == null) return;
		String d = did.toString();
		if (d.startsWith("did:web:")) {
			String host = d.substring("did:web:".length());
			if (host.contains(":")) {
				throw malformed("did", "a declared did:web identity must be the bare venue "
					+ "form (did:web:<hostname>, no path segments)");
			}
			if (!isPublicHostname(host)) {
				throw malformed("did", "did:web requires a public DNS hostname, got: " + host);
			}
			if (!host.equals(getHostname())) {
				throw malformed("did", "did:web host must equal the configured hostname ("
					+ getHostname() + "), got: " + host);
			}
		} else if (d.startsWith("did:key:")) {
			if (convex.core.crypto.util.Multikey.decodePublicKey(
					d.substring("did:key:".length())) == null) {
				throw malformed("did", "did:key must carry a valid Ed25519 multikey");
			}
		} else {
			throw malformed("did", "supported identity methods are did:key and did:web");
		}
	}

	/**
	 * True iff {@code host} is a plausible public DNS name: contains a dot,
	 * no port/IPv6 colon, not "localhost", and not an IPv4 literal.
	 */
	public static boolean isPublicHostname(String host) {
		if (host == null || host.isEmpty()) return false;
		if (host.indexOf(':') >= 0) return false;        // port or IPv6 literal
		if (host.indexOf('.') < 0) return false;          // bare names (localhost, myhost)
		if (host.matches("[0-9.]+")) return false;        // IPv4 literal
		return true;
	}

	/**
	 * The LLM operation an agent whose config names none runs on. An agent
	 * created with a systemPrompt keeps the one in force then.
	 * @return configured op, or the venue's balanced Anthropic model preset if unset
	 */
	public AString getDefaultLlmOperation() {
		AString v = RT.ensureString(config.get(DEFAULT_LLM_OPERATION));
		return (v != null) ? v : Models.DEFAULT_LLM_OPERATION;
	}

	/**
	 * Venue default agent transition operation for new agents that don't
	 * declare one.
	 * @return configured op, or {@code "v/ops/llmagent/chat"} if unset
	 */
	public AString getDefaultTransitionOp() {
		AString v = RT.ensureString(config.get(DEFAULT_TRANSITION_OP));
		return (v != null) ? v : Strings.intern("v/ops/llmagent/chat");
	}

	/**
	 * The venue's time zone: how it shows a date to a reader with no zone of
	 * their own, such as an agent whose owner has set none. Every time the
	 * venue keeps is an instant, which no zone changes.
	 *
	 * @return the configured zone, or the host's when none is configured
	 */
	public ZoneId getTimeZone() {
		ZoneId zone = TimeZones.parse(config.get(TIMEZONE));
		return (zone != null) ? zone : ZoneId.systemDefault();
	}

	/** Whether the venue's time zone is configured, rather than the host's. */
	public boolean isTimeZoneConfigured() {
		return TimeZones.parse(config.get(TIMEZONE)) != null;
	}

	/** Venue default tool-call iteration limit per agent transition — the
	 *  runaway-loop backstop, not a work quota. Overridable per agent via
	 *  {@code config.maxToolIterations}.
	 *  @return configured limit ({@code >= 1}), or {@link #DEFAULT_MAX_TOOL_ITERATIONS} if unset */
	public int getMaxToolIterations() {
		ACell v = config.get(MAX_TOOL_ITERATIONS);
		if (v instanceof CVMLong l && l.longValue() >= 1) {
			return (int) Math.min(l.longValue(), Integer.MAX_VALUE);
		}
		return DEFAULT_MAX_TOOL_ITERATIONS;
	}

	/**
	 * The first configured listener, also used for this venue's own HTTP calls.
	 *
	 * <p>Unlike {@link #getHostname()} this is a socket bind address, not the
	 * advertised public host. When unset, returns {@code null} and the
	 * connector binds all interfaces (0.0.0.0) — preserving the historical
	 * default. Set to {@code "127.0.0.1"} to restrict the venue to loopback.</p>
	 *
	 * @return bind address string, or {@code null} to bind all interfaces
	 */
	public String getBindAddress() {
		return bindings.addresses().isEmpty() ? null : bindings.addresses().get(0);
	}

	/** Configured HTTP listeners in order. Empty means the wildcard bind. */
	public List<String> getBindAddresses() {
		return bindings.addresses();
	}

	/** Whether only explicitly listed listeners may be opened, with no implicit loopback mirror. */
	public boolean hasExplicitBindList() {
		return config.containsKey(BIND_ADDRESSES);
	}

	private record Bindings(List<String> addresses, boolean loopbackOnly) {}

	private Bindings readBindings() {
		AString single = optionalString(config, BIND_ADDRESS, "bindAddress");
		if (!hasExplicitBindList()) {
			if (single == null) return new Bindings(List.of(), false);
			String b = single.toString();
			return new Bindings(List.of(b), b.equals("127.0.0.1") || b.equalsIgnoreCase("localhost") || b.equals("::1"));
		}
		if (single != null) throw malformed("bindAddresses", "cannot be combined with bindAddress");
		AVector<?> entries = optionalStringVector(config, BIND_ADDRESSES, "bindAddresses");
		if (entries == null || entries.count() == 0) throw malformed("bindAddresses", "must be a non-empty array");
		List<String> hosts = new ArrayList<>();
		Set<InetAddress> seen = new LinkedHashSet<>();
		for (long i = 0; i < entries.count(); i++) {
			String host = entries.get(i).toString();
			String path = "bindAddresses[" + i + "]";
			// Literal addresses only: configuration validation must not resolve DNS names.
			InetAddress address;
			if (!HostPolicy.isIpLiteral(host.toLowerCase(Locale.ROOT))) throw malformed(path, IP_LITERAL_REQUIRED);
			try {
				address = InetAddress.getByName(host);
			} catch (UnknownHostException e) {
				throw malformed(path, IP_LITERAL_REQUIRED);
			}
			if (address.isAnyLocalAddress()) throw malformed(path, "cannot be a wildcard address");
			if (!seen.add(address)) throw malformed(path, "duplicates an earlier address");
			hosts.add(host);
		}
		return new Bindings(List.copyOf(hosts), seen.stream().allMatch(InetAddress::isLoopbackAddress));
	}

	private static final String IP_LITERAL_REQUIRED = "must be an IPv4 or IPv6 literal";

	private boolean isLoopbackBind() {
		return bindings.loopbackOnly();
	}

	/**
	 * True for a venue on a person's own machine: bound to loopback with no
	 * {@code trustedProxies}. Any page the person visits can make their browser
	 * call it, so its CORS and Host defaults are strict (security#60). A
	 * loopback venue behind a reverse proxy (the production profile) is a
	 * public venue and keeps the public defaults.
	 */
	private boolean isLocalVenue() {
		if (!isLoopbackBind()) return false;
		ACell proxies = config.get(TRUSTED_PROXIES);
		return proxies == null || (proxies instanceof AVector<?> v && v.count() == 0);
	}

	@SuppressWarnings("unchecked")
	private AMap<AString, ACell> rateLimitConfig() {
		ACell v = config.get(RATE_LIMIT);
		return (v instanceof AMap) ? (AMap<AString, ACell>) v : null;
	}

	private long rateLimitLong(String key, long dflt) {
		AMap<AString, ACell> rl = rateLimitConfig();
		if (rl == null) return dflt;
		CVMLong v = RT.ensureLong(rl.get(Strings.create(key)));
		return (v != null) ? v.longValue() : dflt;
	}

	/**
	 * Whether request rate limiting is enabled. Default: <b>on</b> for a
	 * LAN/public bind, <b>off</b> for a loopback bind (the embedded-venue case,
	 * where the only caller is a trusted local process). An explicit
	 * {@code rateLimit.enabled} always wins.
	 */
	public boolean isRateLimitEnabled() {
		AMap<AString, ACell> rl = rateLimitConfig();
		if (rl != null) {
			ACell e = rl.get(ENABLED);
			if (e != null) return RT.bool(e);
		}
		return !isLoopbackBind();
	}

	/** Sustained request rate per caller (tokens/second). Default 100 — a coarse
	 *  flood backstop, deliberately high, so it should rarely bite a legitimate
	 *  caller. */
	public double getRateLimitRps() {
		return rateLimitLong("rps", 100);
	}

	/** Burst capacity per caller (max tokens). Default 300 — absorbs normal
	 *  bursts, trips only on genuine floods. */
	public double getRateLimitBurst() {
		return rateLimitLong("burst", 300);
	}

	/** Max time (ms) an authentication waits for the ones its address has in
	 *  flight ({@link #getAuthConcurrency}) before shedding with 429. Default
	 *  3000. Keep it under typical client read timeouts so a waiting caller gets
	 *  a clean 429, not a socket timeout. */
	public long getRateLimitBlockMs() {
		return rateLimitLong("blockMs", 3000);
	}

	/** Rejected credentials an address may accumulate per minute before its
	 *  credentials are refused outright (covia#539). Default 20. Counts
	 *  failures, never successful authentications. */
	public double getAuthFailuresPerMinute() {
		return rateLimitLong("authFailuresPerMinute", 20);
	}

	/** Burst of rejected credentials an address may accumulate. Default 40. */
	public double getAuthFailureBurst() {
		return rateLimitLong("authFailureBurst", 40);
	}

	/** Authentications an address may have in flight at once. Default 1: a
	 *  second concurrent attempt waits up to {@code blockMs} for the first,
	 *  so one address cannot fan out outbound DID resolution in parallel. */
	public int getAuthConcurrency() {
		return (int) Math.min(Integer.MAX_VALUE, rateLimitLong("authConcurrency", 1));
	}

	private volatile TrustedProxies trustedProxies;

	/**
	 * The reverse proxies whose {@code X-Forwarded-For} names the client
	 * ({@code trustedProxies}; none by default, so the connection address is
	 * the client). Behind Caddy on the same host list {@code "loopback"}; for a
	 * container behind a host proxy list the bridge network, e.g.
	 * {@code "172.16.0.0/12"}.
	 */
	public TrustedProxies getTrustedProxies() {
		TrustedProxies t = trustedProxies;
		if (t == null) {
			List<String> entries = new ArrayList<>();
			ACell raw = config.get(TRUSTED_PROXIES);
			if (raw instanceof AVector<?> v) {
				for (long i = 0; i < v.count(); i++) {
					AString s = RT.ensureString(v.get(i));
					if (s == null) throw new ConfigurationException("trustedProxies entries must be strings");
					entries.add(s.toString());
				}
			} else if (raw != null) {
				throw new ConfigurationException("trustedProxies must be an array of IP literals, CIDR ranges or \"loopback\"");
			}
			try {
				t = TrustedProxies.parse(entries);
			} catch (IllegalArgumentException e) {
				throw new ConfigurationException(e.getMessage(), e);
			}
			trustedProxies = t;
		}
		return t;
	}

	/**
	 * Get the configured port.
	 * @return Port number, defaults to 8080
	 */
	public int getPort() {
		CVMLong portVal = RT.ensureLong(config.get(PORT));
		return (portVal != null) ? (int) portVal.longValue() : 8080;
	}

	/**
	 * Get the HTTP connector accept-queue (backlog) size.
	 * @return configured value, or {@link #DEFAULT_ACCEPT_QUEUE_SIZE}
	 */
	public int getAcceptQueueSize() {
		CVMLong v = RT.ensureLong(config.get(ACCEPT_QUEUE_SIZE));
		return (v != null) ? (int) v.longValue() : DEFAULT_ACCEPT_QUEUE_SIZE;
	}

	/**
	 * Get the HTTP connector's NIO selector-thread count.
	 * @return configured value, or {@link #DEFAULT_HTTP_SELECTORS}
	 */
	public int getHttpSelectors() {
		CVMLong v = RT.ensureLong(config.get(HTTP_SELECTORS));
		return (v != null) ? (int) v.longValue() : DEFAULT_HTTP_SELECTORS;
	}

	/**
	 * Get the HTTP connector's acceptor-thread count.
	 * @return configured value, or {@link #DEFAULT_HTTP_ACCEPTORS}
	 */
	public int getHttpAcceptors() {
		CVMLong v = RT.ensureLong(config.get(HTTP_ACCEPTORS));
		return (v != null) ? (int) v.longValue() : DEFAULT_HTTP_ACCEPTORS;
	}

	/**
	 * Get the base URL for this venue.
	 *
	 * <p>Checks for an explicit "baseUrl" first, then derives from "hostname"
	 * and "port". Port 443 implies https; standard ports (80/443) are omitted
	 * from the URL. Falls back to {@code http://localhost:8080} if unconfigured.
	 *
	 * @return Base URL string (no trailing slash)
	 */
	public String getBaseUrl() {
		// Explicit baseUrl takes priority
		AString explicit = RT.ensureString(config.get(BASE_URL));
		if (explicit != null) return explicit.toString();

		// Derive from hostname + port
		String host = getHostname();
		int port = getPort();

		String scheme = (port == 443) ? "https" : "http";
		if ((scheme.equals("http") && port == 80) || (scheme.equals("https") && port == 443)) {
			return scheme + "://" + host;
		}
		return scheme + "://" + host + ":" + port;
	}

	// ========== Lattice store accessor ==========

	/**
	 * Get the lattice store path.
	 * @return Store path string: "temp" (default), "memory", or a file path
	 */
	public String getStore() {
		AString storeVal = RT.ensureString(config.get(STORE));
		return (storeVal != null) ? storeVal.toString() : "temp";
	}

	/**
	 * Whether the {@code store} key was explicitly set in config.
	 *
	 * <p>Distinguishes a deliberate {@code "store": "temp"} from a missing key
	 * (which {@link #getStore()} also resolves to {@code "temp"} as a default).
	 * Use this to warn operators that data will not survive a restart when the
	 * fallback fires unintentionally.
	 *
	 * @return true if {@code store} is present in the config map
	 */
	public boolean isStoreConfigured() {
		return config.get(STORE) != null;
	}

	/** Whether {@code store} names a persistent file rather than {@code temp} or {@code memory}. */
	public boolean isPersistentFileStore() {
		String store = getStore();
		return !"temp".equals(store) && !"memory".equals(store);
	}

	/**
	 * Config key for the optional Etch store creation policy (Convex 0.8.11+):
	 * a map passed through to {@link convex.etch.EtchConfig#fromMap} —
	 * {@code version}, {@code mapping}, {@code buildChains},
	 * {@code publicKeyHint}, {@code cipher} ({@code none}, {@code aes-256-ctr},
	 * {@code chacha20}), {@code encryptIndex} — plus the Covia-side {@code key}
	 * field naming the 32-byte encryption key source for encrypted stores: a
	 * hex string (dev/test only), {@code {"env": "VAR"}} (hex in an environment
	 * variable), or {@code {"file": "path"}} (hex in an operator-secured file).
	 * Applies wherever the venue creates an Etch store ({@code store} = file
	 * path or {@code "temp"}).
	 */
	public static final AString ETCH = Strings.intern("etch");
	private static final AString ETCH_KEY = Strings.intern("key");
	/** Covia-side {@code etch.gc} block: store garbage-collection policy (covia#451). */
	private static final AString ETCH_GC = Strings.intern("gc");
	private static final AString ETCH_GC_RETAIN = Strings.intern("retainSuperseded");
	private static final AString ETCH_GC_ON_START = Strings.intern("onStart");

	/**
	 * Compiles the optional Etch creation policy, resolving the {@code key}
	 * source into the key function Convex requires for encrypted stores.
	 * Fail-closed: an invalid field, unresolvable key source, or wrong-sized
	 * key is a configuration error, never a silently-unencrypted store.
	 *
	 * @return compiled Etch configuration, or null when no {@code etch} block
	 *         is configured
	 */
	public convex.etch.EtchConfig getEtchConfig() {
		return getEtchConfig(null);
	}

	/**
	 * Whether venue configuration declares an Etch policy that encrypts stored
	 * values. This is a configuration signal for operator warnings; it does not
	 * resolve or expose key material.
	 *
	 * @return true when {@code etch.cipher} is configured to a non-{@code none}
	 *         cipher
	 */
	public boolean hasEncryptedEtchPolicy() {
		AMap<AString, ACell> etch = RT.castMap(config.get(ETCH));
		if (etch == null) return false;
		AString cipher = RT.ensureString(etch.get(Strings.intern("cipher")));
		return cipher != null && !"none".equalsIgnoreCase(cipher.toString());
	}

	/**
	 * Compiles the optional Etch creation policy with an embedder-supplied key
	 * resolver, mirroring Convex's {@code PeerConfig.getEtchConfig(fn)}: the
	 * function receives the store's public-key hint and returns the 32-byte
	 * master key — sourced however the embedder holds keys (KMS, passphrase
	 * derivation, HSM). No key material touches config, environment, or disk
	 * on this path, and hint stamping/verification is the caller's concern.
	 * Mutually exclusive with the config {@code key} field. With a null
	 * function, the config {@code key} field is resolved under Covia's
	 * conventions (derived key identity auto-stamped as the hint, verified on
	 * open); an encrypted cipher with neither source is then an error at store
	 * creation.
	 *
	 * @param keyFunction embedder key resolver, or null to resolve the config
	 *                    {@code key} field
	 * @return compiled Etch configuration, or null when no {@code etch} block
	 *         is configured
	 */
	public convex.etch.EtchConfig getEtchConfig(
			java.util.function.Function<convex.core.data.AccountKey, byte[]> keyFunction) {
		ACell raw = config.get(ETCH);
		if (raw == null) return null;
		AMap<AString, ACell> etch = RT.castMap(raw);
		if (etch == null) throw malformed("etch", "must be an object");
		ACell keySource = etch.get(ETCH_KEY);
		if (keyFunction != null && keySource != null) {
			throw malformed("etch.key", "both a config key source and an embedder "
				+ "key function were supplied — use exactly one");
		}
		AMap<AString, ACell> convexMap = etch.dissoc(ETCH_KEY).dissoc(ETCH_GC);
		java.util.function.Function<convex.core.data.AccountKey, byte[]> keyFn = keyFunction;
		if (keyFunction == null && keySource != null) {
			byte[] key = resolveEtchKey(keySource);
			// Key identity convention, consistent with venue key management: the
			// 32-byte master key is treated as an Ed25519 seed and identified by
			// its derived public key — the same identifier scheme as venue
			// identity keys and keystore aliases. New files stamp that identity
			// as the Etch v3 public-key hint (unless the operator pins one
			// explicitly), and the key function verifies the file's hint before
			// releasing key material — a wrong key fails at identification with
			// a precise diagnostic, never as a downstream decrypt failure.
			convex.core.data.AccountKey keyId = convex.core.crypto.AKeyPair
				.create(convex.core.data.Blob.wrap(key)).getAccountKey();
			convex.core.data.AccountKey explicit =
				convex.core.data.AccountKey.parse(convexMap.get(Strings.intern("publicKeyHint")));
			convex.core.data.AccountKey expectedHint = (explicit != null) ? explicit : keyId;
			CVMLong version = RT.ensureLong(convexMap.get(Strings.intern("version")));
			if (explicit == null && version != null && version.longValue() == 3) {
				// Hints exist only in the v3 header; stamping is gated on an
				// explicit v3 policy so other version errors keep their own
				// accurate diagnostics.
				convexMap = convexMap.assoc(Strings.intern("publicKeyHint"), keyId);
			}
			keyFn = hint -> {
				if (hint != null && !hint.equals(expectedHint)) {
					throw new ConfigurationException("Etch store is encrypted under key "
						+ hint + " but the configured etch key has identity " + expectedHint
						+ " — wrong key material for this store");
				}
				return key;
			};
		}
		try {
			return convex.etch.EtchConfig.fromMap(convexMap, keyFn);
		} catch (IllegalArgumentException e) {
			throw malformed("etch", e.getMessage()
				+ ((keyFn == null) ? " (configure etch.key, or supply a key function "
					+ "via getEtchConfig(fn) when embedding)" : ""));
		}
	}

	/**
	 * Shape-validates the etch block at construction with a placeholder
	 * resolver, so embedder configs that supply the key function at runtime
	 * ({@link #getEtchConfig(java.util.function.Function)}) still construct.
	 * When the config carries its own {@code key} source, the full compile —
	 * including key resolution — runs now, fail-closed. An encrypted policy
	 * with neither source fails at store creation instead.
	 */
	private void validateEtch() {
		ACell raw = config.get(ETCH);
		if (raw == null) return;
		AMap<AString, ACell> etch = RT.castMap(raw);
		if (etch == null) throw malformed("etch", "must be an object");
		validateEtchGc(etch.get(ETCH_GC));
		if (etch.get(ETCH_KEY) != null) {
			getEtchConfig();
			return;
		}
		try {
			convex.etch.EtchConfig.fromMap(etch.dissoc(ETCH_KEY).dissoc(ETCH_GC), ignored -> null);
		} catch (IllegalArgumentException e) {
			throw malformed("etch", e.getMessage());
		}
	}

	/**
	 * Shape-validates the Covia-side {@code etch.gc} block: an object with boolean
	 * {@code onStart} and {@code retainSuperseded} fields. Fail-closed like the etch
	 * policy — a misspelt or mistyped field is a startup error, never a silently
	 * skipped collection.
	 */
	private void validateEtchGc(ACell raw) {
		if (raw == null) return;
		AMap<AString, ACell> gc = RT.castMap(raw);
		if (gc == null) throw malformed("etch.gc", "must be an object");
		for (AString key : gc.keySet()) {
			if (!ETCH_GC_ON_START.equals(key) && !ETCH_GC_RETAIN.equals(key)) {
				throw malformed("etch.gc", "unknown field '" + key + "' (known: onStart, retainSuperseded)");
			}
			if (!(gc.get(key) instanceof CVMBool)) throw malformed("etch.gc." + key, "must be a boolean");
		}
	}

	/**
	 * Whether the venue garbage-collects its persistent Etch store at startup,
	 * before anything holds a reference into it ({@code etch.gc.onStart},
	 * covia#451). Default false; has no effect on {@code temp}/{@code memory}
	 * stores.
	 */
	public boolean isEtchGcOnStart() {
		AMap<AString, ACell> etch = RT.castMap(config.get(ETCH));
		if (etch == null) return false;
		AMap<AString, ACell> gc = RT.castMap(etch.get(ETCH_GC));
		return gc != null && CVMBool.TRUE.equals(gc.get(ETCH_GC_ON_START));
	}

	/** Retain each superseded store as a separately named checkpoint; default false. */
	public boolean isEtchGcRetainSuperseded() {
		return CVMBool.TRUE.equals(RT.getIn(config, ETCH, ETCH_GC, ETCH_GC_RETAIN));
	}

	/** Resolves the {@code etch.key} source to the raw 32-byte encryption key. */
	private byte[] resolveEtchKey(ACell keySource) {
		return resolveKeySource(keySource, "etch.key");
	}

	/**
	 * Resolves a 32-byte key as {@code seed} and {@code etch.key} take it: a hex
	 * string in the config itself, {@code {"env": name}} for hex in an
	 * environment variable, or {@code {"file": path}} for hex in a file, such as
	 * a mounted Kubernetes Secret. What is read from a variable or file is
	 * trimmed, as a value written there often ends with a newline. Fail-closed:
	 * anything else, an unset variable, an unreadable file or a value that is
	 * not 32 bytes of hex is a configuration error.
	 *
	 * @param source The configured source
	 * @param field The setting's path, for the error
	 * @return The key's 32 bytes
	 */
	static byte[] resolveKeySource(ACell source, String field) {
		String hex;
		if (source instanceof AString s) {
			hex = s.toString();
		} else {
			AMap<AString, ACell> m = (source instanceof AMap<?, ?>) ? RT.castMap(source) : null;
			AString env = (m != null) ? RT.ensureString(m.get(KEY_ENV)) : null;
			AString file = (m != null) ? RT.ensureString(m.get(KEY_FILE)) : null;
			if (env != null) {
				String value = System.getenv(env.toString());
				if (value == null) throw malformed(field, KEY_SOURCE_ENV_UNSET.formatted(env));
				hex = value.trim();
			} else if (file != null) {
				try {
					hex = java.nio.file.Files.readString(java.nio.file.Path.of(file.toString())).trim();
				} catch (java.io.IOException e) {
					throw malformed(field, KEY_SOURCE_FILE_UNREADABLE.formatted(file, e.getMessage()));
				}
			} else {
				throw malformed(field, KEY_SOURCE_SHAPE);
			}
		}
		convex.core.data.Blob key = convex.core.data.Blob.fromHex(hex);
		if (key == null || key.count() != 32) throw malformed(field, KEY_SOURCE_SIZE);
		return key.getBytes();
	}

	/**
	 * Get the venue identity seed (Ed25519, 32 bytes) from the {@code seed}
	 * setting, read from its environment variable or file when it names one.
	 * @return Hex seed string, or null if not configured
	 */
	public String getSeed() {
		ACell source = config.get(SEED);
		return (source == null) ? null : convex.core.data.Blob.wrap(resolveKeySource(source, "seed")).toHexString();
	}

	/**
	 * Get the venue identity keystore block, or null if not configured.
	 * See {@link #KEYSTORE} for the field contract.
	 */
	@SuppressWarnings("unchecked")
	public AMap<AString, ACell> getKeystore() {
		ACell raw = config.get(KEYSTORE);
		return (raw instanceof AMap) ? (AMap<AString, ACell>) raw : null;
	}

	/**
	 * Get the configured secrets bootstrap map.
	 *
	 * <p>Returns the raw {@code secrets} map from config — the engine's
	 * bootstrap path is responsible for resolving each top-level key
	 * (e.g. {@code "venue"}, {@code "public"}, or a literal DID) into a
	 * concrete user DID and writing the inner {@code name → value} entries
	 * into that user's encrypted secret store.</p>
	 *
	 * @return Secrets map, or null if not configured
	 */
	@SuppressWarnings("unchecked")
	public AMap<AString, ACell> getSecrets() {
		ACell raw = config.get(SECRETS);
		if (raw instanceof AMap) return (AMap<AString, ACell>) raw;
		return null;
	}

	// ========== Storage accessors ==========

	/**
	 * Get the storage type.
	 * @return Storage type string, defaults to "lattice"
	 */
	public AString getStorageType() {
		AMap<AString, ACell> storageConfig = RT.ensureMap(config.get(STORAGE));
		if (storageConfig != null) {
			AString contentValue = RT.ensureString(storageConfig.get(CONTENT));
			if (contentValue != null) return contentValue;
		}
		return STORAGE_TYPE_LATTICE;
	}

	/**
	 * Get the storage path (for file/dlfs storage).
	 * @return Storage path, or null if not configured
	 */
	public String getStoragePath() {
		AMap<AString, ACell> storageConfig = RT.ensureMap(config.get(STORAGE));
		if (storageConfig != null) {
			AString pathValue = RT.ensureString(storageConfig.get(PATH));
			if (pathValue != null) return pathValue.toString();
		}
		return null;
	}

	/**
	 * Get the maximum content upload size.
	 * @return Maximum size in bytes, defaults to 100MB
	 */
	public long getMaxContentSize() {
		CVMLong cv = RT.ensureLong(config.get(MAX_CONTENT_SIZE));
		if (cv != null) return cv.longValue();
		return DEFAULT_MAX_CONTENT_SIZE;
	}

	// ========== DLFS accessors ==========

	/**
	 * Check if DLFS WebDAV is enabled.
	 * Requires {"webdav": {"enabled": true}} in config.
	 * @return true if WebDAV should be mounted
	 */
	public boolean isWebDAVEnabled() {
		AMap<AString, ACell> webdavConfig = RT.ensureMap(config.get(WEBDAV));
		if (webdavConfig == null) return false;
		return RT.bool(webdavConfig.get(ENABLED));
	}

	// ========== File adapter accessors ==========

	/**
	 * Get the FileAdapter configuration section.
	 *
	 * <p>Expected shape:
	 * <pre>
	 * {
	 *   "file": {
	 *     "roots": {
	 *       "workspace": "/srv/agent-workspace",
	 *       "data":      { "path": "/srv/data", "readOnly": true },
 *       "documents": { "dlfs": "vault", "subpath": "agent-output" }
	 *     }
	 *   }
	 * }
	 * </pre>
	 *
	 * <p>If the {@code roots} map is absent or empty, the FileAdapter has no
	 * roots.
	 *
	 * <p>A per-root entry may also be {@code {"temp": true, "prefix": "...",
	 * "path": "..."}} to materialise a fresh temp directory at startup
	 * (with optional prefix and parent dir) that is deleted when the root is
	 * removed or the adapter closes.
	 * A DLFS entry may specify a provider-relative {@code subpath}; that subtree
	 * is created lazily and becomes the root's logical path and capability jail.
	 *
	 * @return File config map, or null if not configured
	 */
	public AMap<AString, ACell> getFileConfig() {
		return RT.ensureMap(config.get(FILE));
	}

	// ========== Auth accessors ==========

	/**
	 * Get the auth configuration section.
	 * @return Auth config map, or null if not configured
	 */
	public AMap<AString, ACell> getAuthConfig() {
		return RT.ensureMap(config.get(AUTH));
	}

	/**
	 * Get the JWT token expiry in seconds.
	 * @return Token expiry in seconds, defaults to 86400 (24 hours)
	 */
	public long getTokenExpiry() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		if (authConfig != null) {
			CVMLong expiry = RT.ensureLong(authConfig.get(TOKEN_EXPIRY));
			if (expiry != null) return expiry.longValue();
		}
		return Auth.DEFAULT_TOKEN_EXPIRY;
	}

	/**
	 * The raw {@code auth.public.caps} value, used to derive the capability
	 * grant scope applied to unauthenticated (public) callers. Returns {@code null}
	 * when unconfigured (the caller then applies the secure read-only default),
	 * the literal string {@code "unrestricted"} to opt out of any scope, or an
	 * explicit capability vector to use as the scope.
	 *
	 * @return the configured value, or null if {@code auth.public.caps} is absent
	 */
	public ACell getPublicCapsConfig() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		if (authConfig == null) return null;
		AMap<AString, ACell> publicConfig = RT.ensureMap(authConfig.get(PUBLIC));
		if (publicConfig == null) return null;
		return publicConfig.get(CAPS);
	}

	/**
	 * Whether public (anonymous) access is enabled.
	 * Reads auth.public.enabled, defaults to true.
	 * @return true if public access is enabled
	 */
	public boolean isPublicAccess() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		if (authConfig != null) {
			AMap<AString, ACell> publicConfig = RT.ensureMap(authConfig.get(PUBLIC));
			if (publicConfig != null) {
				ACell enabledVal = publicConfig.get(ENABLED);
				return (enabledVal == null) || RT.bool(enabledVal);
			}
		}
		return true;
	}

	/**
	 * Whether authenticated DIDs are automatically registered on first use.
	 * Defaults to false: authenticating an identity is not itself authority to
	 * create an account at this venue. Public test venues can opt in with
	 * {@code "users": {"autoCreate": true}}.
	 */
	public boolean isUserAutoCreate() {
		AMap<AString, ACell> users = RT.ensureMap(config.get(USERS));
		if (users == null) return false;
		ACell value = users.get(AUTO_CREATE);
		return value != null && RT.bool(value);
	}

	/**
	 * Named venue users to provision on first boot. Each map entry is keyed by
	 * local username and may declare {@code authenticationKeys: [did:key:...]}.
	 * The engine applies these keys only when no authenticator history exists;
	 * subsequent startup never rotates or reactivates identity material.
	 */
	public AMap<AString, ACell> getUserBootstrapConfig() {
		AMap<AString, ACell> users = RT.ensureMap(config.get(USERS));
		return (users != null) ? RT.ensureMap(users.get(BOOTSTRAP)) : null;
	}

	/**
	 * Whether a bearer credential must name this venue in {@code aud}
	 * ({@code auth.requireAud}, default {@code true}), as RFC 8725 §3.9 requires
	 * of JWTs whose issuer serves more than one recipient. Off, a credential
	 * without {@code aud} is accepted; a present {@code aud} that does not name
	 * this venue is refused either way.
	 */
	public boolean isRequireAud() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		if (authConfig != null) {
			ACell v = authConfig.get(REQUIRE_AUD);
			if (v != null) return RT.bool(v);
		}
		return true;
	}

	/**
	 * Whether a bearer credential must expire ({@code auth.requireExp}, default
	 * {@code true}): a self-issued JWT without {@code exp}, or a UCAN bearer with
	 * {@code exp: null}, is refused. Off for a dev venue that wants long-lived
	 * hand-minted tokens. Transport grants (UCAN proofs) are not bearers and are
	 * unaffected.
	 */
	public boolean isRequireExp() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		if (authConfig != null) {
			ACell v = authConfig.get(REQUIRE_EXP);
			if (v != null) return RT.bool(v);
		}
		return true;
	}

	/**
	 * Whether an authenticated connection to another venue must prove the
	 * venue's DID before sending it a credential ({@code auth.requireVenueProof},
	 * default {@code true}), by the mechanisms {@code auth.venueProof} lists.
	 * Off, the venue takes the DID a target claims at its address, for test
	 * venues whose DID cannot be proven where they are served.
	 */
	public boolean isRequireVenueProof() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		if (authConfig != null) {
			ACell v = authConfig.get(REQUIRE_VENUE_PROOF);
			if (v != null) return RT.bool(v);
		}
		return true;
	}

	/**
	 * Optional cap on a bearer credential's remaining lifetime in seconds
	 * ({@code auth.maxTokenLifetime}): a credential expiring further ahead than
	 * this is refused. 0 (the default) means no cap — a production venue sets
	 * one; a dev venue need not.
	 */
	public long getMaxTokenLifetime() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		if (authConfig != null) {
			CVMLong v = RT.ensureLong(authConfig.get(MAX_TOKEN_LIFETIME));
			if (v != null) return v.longValue();
		}
		return 0;
	}

	/**
	 * Additional accepted JWT audiences from {@code auth.acceptedAudiences} — an
	 * array of strings extending the allowlist beyond the venue's own DID(s).
	 * @return the configured array, or null if unset
	 */
	public AVector<ACell> getAcceptedAudiences() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		return (authConfig != null) ? RT.ensureVector(authConfig.get(ACCEPTED_AUDIENCES)) : null;
	}

	/**
	 * Exact destinations for a login handoff code, from {@code auth.loginRedirectUris}.
	 * @return the configured array, or null if unset
	 */
	public AVector<ACell> getLoginRedirectUris() {
		AMap<AString, ACell> authConfig = getAuthConfig();
		return (authConfig != null) ? RT.ensureVector(authConfig.get(LOGIN_REDIRECT_URIS)) : null;
	}

	// ========== Protocol config accessors ==========

	/**
	 * Get the configured venue module entries — external adapter jars loaded
	 * at boot. Each entry is a path string or a {@code {path, sha256?}} map.
	 * @return The modules config value, or null if none configured
	 */
	public ACell getModules() {
		return config.get(MODULES);
	}

	/**
	 * Whether the runtime module lifecycle operations
	 * ({@code v/ops/venue/module/load} / {@code unload}) are permitted.
	 * Default <b>off</b>: loading code into the venue process is an operator
	 * decision, so it must be switched on explicitly.
	 */
	public boolean isDynamicModulesEnabled() {
		AMap<AString, ACell> dyn = optionalMap(config, DYNAMIC_MODULES, "dynamicModules");
		return dyn != null && optionalBoolean(dyn, ENABLED, "dynamicModules.enabled", false);
	}

	/**
	 * Staging directory for runtime module loads. A runtime {@code module}
	 * reference is resolved inside this directory unless
	 * {@link #isDynamicModulesAnyPath()} widens the policy.
	 * Default {@value #DEFAULT_MODULES_DIR}.
	 */
	public String getDynamicModulesDir() {
		AMap<AString, ACell> dyn = optionalMap(config, DYNAMIC_MODULES, "dynamicModules");
		AString dir = (dyn != null) ? optionalString(dyn, Strings.intern("dir"), "dynamicModules.dir") : null;
		return (dir != null) ? dir.toString() : DEFAULT_MODULES_DIR;
	}

	/**
	 * Whether a runtime module load may name ANY filesystem path rather than
	 * only a jar inside the staging directory. Default off.
	 */
	public boolean isDynamicModulesAnyPath() {
		AMap<AString, ACell> dyn = optionalMap(config, DYNAMIC_MODULES, "dynamicModules");
		return dyn != null && optionalBoolean(dyn, Strings.intern("anyPath"), "dynamicModules.anyPath", false);
	}

	/**
	 * Get the MCP configuration section.
	 * @return MCP config map, or null if MCP is not configured
	 */
	public AMap<AString, ACell> getMCPConfig() {
		return RT.ensureMap(config.get(MCP));
	}

	/** In {@code mcp}: the most the venue waits for a tool it calls on another MCP server, in milliseconds. */
	public static final AString OUTBOUND_TOOL_CALL_TIMEOUT = Strings.intern("outboundToolCallTimeout");
	/** What {@code mcp.outboundToolCallTimeout} is when not set: an hour, as {@code mcp.toolCallTimeout} is. */
	public static final long DEFAULT_OUTBOUND_TOOL_CALL_TIMEOUT = 3_600_000L;
	/** The most {@code mcp.outboundToolCallTimeout} may be: thirty days. */
	private static final long MAX_OUTBOUND_TOOL_CALL_TIMEOUT = 30L * 24 * 3_600_000;

	/**
	 * The most the venue waits for the answer to a tool it calls on another
	 * MCP server, in milliseconds ({@code mcp.outboundToolCallTimeout}).
	 */
	public long getMCPOutboundToolCallTimeout() {
		AMap<AString, ACell> mcp = getMCPConfig();
		return (mcp != null && mcp.get(OUTBOUND_TOOL_CALL_TIMEOUT) instanceof CVMLong ms)
			? ms.longValue() : DEFAULT_OUTBOUND_TOOL_CALL_TIMEOUT;
	}

	private AMap<AString, ACell> getMCPAuthConfig() {
		AMap<AString, ACell> mcp = getMCPConfig();
		ACell raw = (mcp == null) ? null : mcp.get(AUTH);
		if (raw == null) return null;
		AMap<AString, ACell> auth = RT.ensureMap(raw);
		if (auth == null) {
			throw new ConfigurationException("mcp.auth must be an object");
		}
		return auth;
	}

	/**
	 * Whether the MCP transport requires a bearer-authenticated caller.
	 *
	 * <p>{@code mcp.auth.required} defaults to the inverse of venue-wide public
	 * access. An MCP DID allowlist also implies authentication. An explicit
	 * {@code false} never re-opens MCP when venue-wide public access is disabled.
	 * Discovery metadata remains public independently of this setting.</p>
	 *
	 * @return true when anonymous MCP transport requests must be rejected
	 */
	public boolean isMCPAuthRequired() {
		AMap<AString, ACell> auth = getMCPAuthConfig();
		ACell raw = (auth == null) ? null : auth.get(REQUIRED);
		if (raw != null && !(raw instanceof CVMBool)) {
			throw new ConfigurationException("mcp.auth.required must be a boolean");
		}
		boolean configuredRequired = (raw == null) ? !isPublicAccess() : CVMBool.TRUE.equals(raw);
		return configuredRequired || !isPublicAccess() || !getMCPAllowedDids().isEmpty();
	}

	/**
	 * Authenticated caller DIDs allowed to use the MCP transport. Empty means
	 * every admitted authenticated DID is allowed.
	 *
	 * @return immutable DID allowlist
	 */
	public Set<String> getMCPAllowedDids() {
		AMap<AString, ACell> auth = getMCPAuthConfig();
		ACell raw = (auth == null) ? null : auth.get(ALLOWED_DIDS);
		if (raw == null) return Set.of();
		if (!(raw instanceof AVector<?> vector)) {
			throw new ConfigurationException("mcp.auth.allowedDids must be an array of DID strings");
		}
		LinkedHashSet<String> result = new LinkedHashSet<>();
		for (long i = 0; i < vector.count(); i++) {
			AString entry = RT.ensureString(vector.get(i));
			String did = (entry == null) ? null : entry.toString();
			if (did == null || !did.startsWith("did:") || did.length() <= 4) {
				throw new ConfigurationException(
					"mcp.auth.allowedDids entries must be non-empty DID strings");
			}
			try {
				if (convex.auth.did.DID.fromString(did) == null) {
					throw new ConfigurationException(
						"mcp.auth.allowedDids entry is not a valid DID: " + did);
				}
			} catch (RuntimeException e) {
				throw new ConfigurationException(
					"mcp.auth.allowedDids entry is not a valid DID: " + did, e);
			}
			result.add(did);
		}
		return Set.copyOf(result);
	}

	/**
	 * Get the A2A configuration section.
	 * @return A2A config map, or null if A2A is not configured
	 */
	public AMap<AString, ACell> getA2AConfig() {
		return RT.ensureMap(config.get(A2A));
	}

	/**
	 * Whether MCP is configured.
	 * @return true if MCP configuration is present
	 */
	public boolean hasMCP() {
		return getMCPConfig() != null;
	}

	/**
	 * Whether A2A is configured.
	 * @return true if A2A configuration is present
	 */
	public boolean hasA2A() {
		return getA2AConfig() != null;
	}

	/**
	 * Whether the "Fix MCP Strings" workaround is enabled.
	 * @return true if the venue should re-parse JSON-string arguments into
	 *         their declared object/array shape (defaults to true)
	 */
	public boolean isFixMcpStrings() {
		ACell v = config.get(FIX_MCP_STRINGS);
		return (v == null) || RT.bool(v);
	}

	/**
	 * Output-schema validation mode applied when a one-shot job completes:
	 * {@code "off"} (default — no validation, no logging), {@code "warn"} (log a
	 * warning if the result does not match the operation's output schema), or
	 * {@code "strict"} (fail the job). This is an operator decision (venue
	 * config), distinct from the per-operation {@code strict} flag that governs
	 * input validation — and off by default, so nothing is validated or logged
	 * unless an operator opts in.
	 */
	public String getOutputValidation() {
		AString v = RT.ensureString(config.get(OUTPUT_VALIDATION));
		return (v != null) ? v.toString() : "off";
	}

	// ========== Server config accessors ==========

	/**
	 * Parsed CORS policy. Exact origins use browser origin semantics (scheme,
	 * literal host, and effective port); the loopback sentinel never performs a
	 * DNS lookup, avoiding DNS-rebinding expansion of the allow-list.
	 */
	public static final class CorsPolicy {
		private final boolean enabled;
		private final boolean anyOrigin;
		private final boolean loopback;
		private final List<String> origins;
		private final List<ParsedOrigin> parsedOrigins;

		private CorsPolicy(boolean enabled, boolean anyOrigin, boolean loopback,
				List<String> origins) {
			this.enabled = enabled;
			this.anyOrigin = anyOrigin;
			this.loopback = loopback;
			this.origins = List.copyOf(origins);
			this.parsedOrigins = this.origins.stream()
				.map(origin -> ParsedOrigin.parseConfigured(origin, "corsOrigins entry"))
				.toList();
		}

		public boolean enabled() { return enabled; }
		public boolean anyOrigin() { return anyOrigin; }
		public boolean loopback() { return loopback; }
		public List<String> origins() { return origins; }

		/**
		 * Returns the value to emit in Access-Control-Allow-Origin, or null when
		 * the request origin is not allowed. The caller echoes the original,
		 * browser-serialised origin for specific policies and emits {@code *} only
		 * for the wildcard policy.
		 */
		public String allowedOriginHeader(String requestOrigin) {
			if (!enabled || requestOrigin == null) return null;
			ParsedOrigin candidate;
			try {
				candidate = ParsedOrigin.parse(requestOrigin, "Origin header");
			} catch (IllegalArgumentException e) {
				return null;
			}
			if (anyOrigin) return "*";
			if (parsedOrigins.contains(candidate)) return requestOrigin;
			if (loopback && candidate.isLiteralLoopback()) return requestOrigin;
			return null;
		}
	}

	/** Normalised RFC 6454-style HTTP(S) origin tuple. */
	private record ParsedOrigin(String scheme, String host, int port) {
		/** Javalin's legacy allowHost accepted a bare host and supplied HTTPS. */
		static ParsedOrigin parseConfigured(String raw, String label) {
			String value = (raw != null && !raw.contains("://")) ? "https://" + raw : raw;
			try {
				return parse(value, label);
			} catch (IllegalArgumentException e) {
				throw new ConfigurationException(e.getMessage(), e);
			}
		}

		static ParsedOrigin parse(String raw, String label) {
			if (raw == null || raw.isBlank()) {
				throw new IllegalArgumentException(label + " must not be empty");
			}
			try {
				URI uri = new URI(raw);
				String scheme = uri.getScheme();
				String host = uri.getHost();
				if (scheme == null || host == null || uri.isOpaque()
						|| uri.getRawUserInfo() != null || uri.getRawQuery() != null
						|| uri.getRawFragment() != null
						|| (uri.getRawPath() != null && !uri.getRawPath().isEmpty())) {
					throw new IllegalArgumentException(label + " is not an origin: " + raw);
				}
				scheme = scheme.toLowerCase(Locale.ROOT);
				if (!"http".equals(scheme) && !"https".equals(scheme)) {
					throw new IllegalArgumentException(label + " must use http or https: " + raw);
				}
				host = host.toLowerCase(Locale.ROOT);
				if (host.startsWith("[") && host.endsWith("]")) {
					host = host.substring(1, host.length() - 1);
				}
				int port = uri.getPort();
				if (port > 65535) {
					throw new IllegalArgumentException(label + " has an invalid port: " + raw);
				}
				if (port < 0) port = "https".equals(scheme) ? 443 : 80;
				return new ParsedOrigin(scheme, host, port);
			} catch (URISyntaxException e) {
				throw new IllegalArgumentException(label + " is not a valid origin: " + raw, e);
			}
		}

		boolean isLiteralLoopback() {
			return "localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host);
		}
	}

	/**
	 * Whether a page of the given browser origin may open a WebSocket here: one
	 * {@link #getCorsPolicy} allows, or the venue's own, as its configured
	 * {@code baseUrl} names it. The request's {@code Host} says nothing, since
	 * a page can have its own name resolve to this venue.
	 */
	public boolean allowsSocketOrigin(String origin) {
		if (getCorsPolicy().allowedOriginHeader(origin) != null) return true;
		String own = ownOrigin();
		if (own == null) return false;
		try {
			return ParsedOrigin.parse(own, "baseUrl").equals(ParsedOrigin.parse(origin, "Origin header"));
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	/** The origin of the venue's own pages, as its configured {@code baseUrl} names it, or null if none does. */
	private String ownOrigin() {
		AString base = RT.ensureString(config.get(BASE_URL));
		if (base == null) return null;
		try {
			URI own = URI.create(base.toString());
			String origin = own.getScheme() + "://" + own.getRawAuthority();
			ParsedOrigin.parse(origin, "baseUrl");
			return origin;
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	/**
	 * Parse {@code corsOrigins}. Supported forms:
	 * <ul>
	 *   <li>omitted: {@code "loopback"}, {@link #COVIA_APP_ORIGINS} and the
	 *       origin of {@code baseUrl} for a local venue (loopback bind, no
	 *       {@code trustedProxies}), otherwise
	 *       {@code "*"} (security#60). A local venue is reachable from any page
	 *       the person visits, so by default only pages served from their own
	 *       machine and Covia's own apps may read its responses; any other
	 *       hosted page that should reach it must be listed.</li>
	 *   <li>{@code "*"}: allow every valid HTTP(S) origin</li>
	 *   <li>one origin string: allow that origin</li>
	 *   <li>an array: allow all listed origins; may include {@code "loopback"}</li>
	 *   <li>{@code "loopback"}: literal localhost / IPv4 / IPv6 loopback, any port</li>
	 *   <li>{@code false}, {@code "none"}, or an empty array: disable CORS</li>
	 * </ul>
	 * Invalid or ambiguous forms fail at startup rather than widening to {@code *}.
	 */
	public CorsPolicy getCorsPolicy() {
		ACell raw = config.get(CORS_ORIGINS);
		if (raw == null) {
			if (!isLocalVenue()) return new CorsPolicy(true, true, false, List.of());
			ArrayList<String> origins = new ArrayList<>(COVIA_APP_ORIGINS);
			// A browser sends the Origin of the venue's own page on a POST too
			String own = ownOrigin();
			if (own != null) origins.add(own);
			return new CorsPolicy(true, false, true, origins);
		}
		if (CVMBool.FALSE.equals(raw)) return new CorsPolicy(false, false, false, List.of());

		ArrayList<String> values = new ArrayList<>();
		if (raw instanceof AString s) {
			values.add(s.toString());
		} else if (raw instanceof AVector<?> vector) {
			for (long i = 0; i < vector.count(); i++) {
				AString value = RT.ensureString(vector.get(i));
				if (value == null) {
					throw new ConfigurationException("corsOrigins array entries must be strings");
				}
				values.add(value.toString());
			}
		} else {
			throw new ConfigurationException(
				"corsOrigins must be a string, an array of strings, or false");
		}

		if (values.isEmpty()) return new CorsPolicy(false, false, false, List.of());
		LinkedHashSet<String> exact = new LinkedHashSet<>();
		boolean any = false;
		boolean loopback = false;
		boolean none = false;
		for (String value : values) {
			switch (value) {
				case "*" -> any = true;
				case "loopback" -> loopback = true;
				case "none" -> none = true;
				default -> {
					ParsedOrigin.parseConfigured(value, "corsOrigins entry");
					exact.add(value);
				}
			}
		}
		if (none) {
			if (values.size() != 1) {
				throw new ConfigurationException(
					"corsOrigins 'none' cannot be combined with allowed origins");
			}
			return new CorsPolicy(false, false, false, List.of());
		}
		return new CorsPolicy(true, any, loopback, new ArrayList<>(exact));
	}

	/**
	 * Which host names the venue answers to, from the {@code Host} header (and
	 * {@code X-Forwarded-Host} from a trusted proxy). A DNS-rebinding page points
	 * its own name at the venue's address and then makes same-origin requests,
	 * which CORS never sees; refusing names the venue was not configured under
	 * closes that (security#60).
	 *
	 * <p>An IP literal is always accepted, since rebinding needs a name the
	 * attacker controls, and so are {@code localhost} and {@code *.localhost},
	 * which browsers resolve to loopback themselves. Beyond those the venue
	 * accepts its {@code hostname}, the host of {@code baseUrl}, and any name in
	 * {@code allowedHosts}.</p>
	 *
	 * @param enforced whether the check runs at all
	 * @param names lower-case names accepted beyond IP literals and localhost
	 */
	public record HostPolicy(boolean enforced, Set<String> names) {
		public HostPolicy {
			names = Set.copyOf(names);
		}

		/**
		 * Whether a request naming this host may be answered.
		 * @param hostHeader a {@code Host} or {@code X-Forwarded-Host} value,
		 *        with or without a port; null or blank is allowed (not a browser)
		 */
		public boolean allows(String hostHeader) {
			if (!enforced || hostHeader == null || hostHeader.isBlank()) return true;
			String host = hostOf(hostHeader);
			if (host == null) return false;
			if (isIpLiteral(host)) return true;
			if (host.equals("localhost") || host.endsWith(".localhost")) return true;
			return names.contains(host);
		}

		/** The host of a {@code Host} value, lower case without port or brackets, or null if malformed. */
		static String hostOf(String hostHeader) {
			String h = hostHeader.trim().toLowerCase(Locale.ROOT);
			// A forwarded header may list several hops; the first is the client's.
			int comma = h.indexOf(',');
			if (comma >= 0) h = h.substring(0, comma).trim();
			if (h.startsWith("[")) {
				int end = h.indexOf(']');
				if (end < 0) return null;
				String rest = h.substring(end + 1);
				if (!rest.isEmpty() && !rest.matches(":[0-9]{1,5}")) return null;
				return h.substring(1, end);
			}
			int colon = h.indexOf(':');
			if (colon >= 0) {
				if (!h.substring(colon).matches(":[0-9]{1,5}")) return null;
				h = h.substring(0, colon);
			}
			if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
			if (h.isEmpty() || !h.matches("[a-z0-9._-]+")) return null;
			return h;
		}

		static boolean isIpLiteral(String host) {
			if (host.indexOf(':') >= 0) return host.matches("[0-9a-f:.]+");
			return host.matches("(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"
				+ "(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}");
		}
	}

	/**
	 * Parse {@code allowedHosts} into the venue's {@link HostPolicy}:
	 * <ul>
	 *   <li>omitted: checked for a local venue (loopback bind, no
	 *       {@code trustedProxies}), where the only legitimate names are
	 *       loopback ones and the venue's own; not checked on a LAN or public
	 *       bind or behind a proxy, whose names the venue cannot know</li>
	 *   <li>{@code "*"}: never checked</li>
	 *   <li>an array of host names: checked on any bind, accepting these names
	 *       as well as the venue's {@code hostname} and {@code baseUrl} host</li>
	 * </ul>
	 */
	public HostPolicy getHostPolicy() {
		ACell raw = config.get(ALLOWED_HOSTS);
		if (raw instanceof AString s && s.toString().equals("*")) {
			return new HostPolicy(false, Set.of());
		}
		LinkedHashSet<String> names = new LinkedHashSet<>();
		boolean enforced;
		if (raw == null) {
			enforced = isLocalVenue();
		} else if (raw instanceof AVector<?> vector) {
			enforced = true;
			for (long i = 0; i < vector.count(); i++) {
				AString value = RT.ensureString(vector.get(i));
				String host = (value == null) ? null : HostPolicy.hostOf(value.toString());
				if (host == null || value.toString().contains(",")) {
					throw new ConfigurationException(
						"allowedHosts entries must be host names, got: " + vector.get(i));
				}
				names.add(host);
			}
		} else {
			throw new ConfigurationException(
				"allowedHosts must be an array of host names or \"*\"");
		}
		String hostname = HostPolicy.hostOf(getHostname());
		if (hostname != null) names.add(hostname);
		AString baseUrl = RT.ensureString(config.get(BASE_URL));
		if (baseUrl != null) {
			try {
				String host = new URI(baseUrl.toString()).getHost();
				if (host != null) {
					String h = HostPolicy.hostOf(host);
					if (h != null) names.add(h);
				}
			} catch (URISyntaxException e) {
				// validateBaseUrl reports it
			}
		}
		return new HostPolicy(enforced, names);
	}

	/**
	 * Whether to emit the {@code access-control-allow-private-network} response
	 * header, which lets a public web origin reach this venue on a
	 * private/loopback address from the browser (Chrome Private Network Access).
	 *
	 * <p><b>Default follows the bind (covia#286):</b> a loopback-bound venue
	 * answers PNA preflights, so a hosted https page can reach the user's own
	 * localhost venue — the venue is reachable only from its own machine, which
	 * is exactly the case PNA is meant to permit with server consent. A public-
	 * or LAN-bound venue keeps it off: PNA protects private networks from public
	 * origins, and a public-internet venue never receives a PNA preflight anyway.
	 * The same loopback signal already gates the rate-limit default.</p>
	 *
	 * <p>An explicit {@code allowPrivateNetwork} setting overrides the default in
	 * either direction — set {@code true} to answer PNA preflights on a non-
	 * loopback dev venue (accepting that a public origin may then reach it across
	 * the private network), or {@code false} to refuse them even on loopback.</p>
	 */
	public boolean isAllowPrivateNetwork() {
		ACell v = config.get(ALLOW_PRIVATE_NETWORK);
		if (v != null) return RT.bool(v);   // explicit override, either direction
		return isLoopbackBind();
	}

	/**
	 * Whether the venue's own sign-in page and content endpoints carry the
	 * browser hardening defaults ({@code covia.venue.server.SecurityHeaders}:
	 * framing denied and no referrer on {@code /login}, {@code nosniff} on
	 * stored content). Defaults only, never applied to an embedder's routes.
	 * On by default; {@code securityHeaders: false} turns them off. HSTS is not
	 * among them: only the TLS terminator knows whether the origin is https
	 * (#537, #569).
	 */
	public boolean isSecurityHeaders() {
		ACell v = config.get(SECURITY_HEADERS);
		return v == null || RT.bool(v);
	}

	/**
	 * Whether the venue accepts private (memory-only) jobs (#192): invoked with
	 * {@code private: true}, never persisted — no record in the caller's job
	 * index, no lattice write, no recovery, gone on restart. Off by default;
	 * a private request against a venue without this is an error, never a
	 * silent downgrade to a persisted job.
	 */
	public boolean isPrivateJobsEnabled() {
		ACell v = config.get(ENABLE_PRIVATE_JOBS);
		return (v != null) && RT.bool(v);
	}

	/**
	 * Whether read-only result-oriented invocations must still be recorded.
	 * Defaults to false: a declared read-only operation may use a transient Job
	 * for {@code run} and {@code invokeInternal}.
	 */
	public boolean isRecordReadOnlyOperations() {
		ACell v = config.get(RECORD_READ_ONLY_OPERATIONS);
		return (v != null) && RT.bool(v);
	}

	/**
	 * Venue default for recording an agent's tool calls from the start, for
	 * agents whose {@code config.recordToolCalls} is unset. Defaults to false:
	 * a call is recorded only if it outlasts its time limit.
	 */
	public boolean isRecordToolCalls() {
		ACell v = config.get(RECORD_TOOL_CALLS);
		return (v != null) && RT.bool(v);
	}

	/**
	 * Whether a scheduled event that did not state a {@code track} preference
	 * fires as a durable Job ({@code scheduler.trackJobs}). Defaults to false:
	 * a scheduled fire is a transient Job unless the event, or the operator
	 * via {@link #isForceTrackScheduledJobs()}, says otherwise.
	 */
	public boolean isTrackScheduledJobs() {
		return schedulerBool(TRACK_JOBS);
	}

	/**
	 * Whether every scheduled fire is a durable Job regardless of the event's
	 * own {@code track} choice ({@code scheduler.forceTrackJobs}). Defaults to
	 * false. Resolved at fire time, so enabling it covers events already queued.
	 */
	public boolean isForceTrackScheduledJobs() {
		return schedulerBool(FORCE_TRACK_JOBS);
	}

	/**
	 * How many due scheduled events the venue starts at once
	 * ({@code scheduler.maxConcurrency}), at least 1; defaults to
	 * {@link #DEFAULT_SCHEDULER_MAX_CONCURRENCY}. An event holds its place
	 * until its operation's invocation returns, not until its Job finishes.
	 */
	public int getSchedulerMaxConcurrency() {
		ACell block = config.get(SCHEDULER);
		if (block instanceof AMap) {
			@SuppressWarnings("unchecked")
			ACell v = ((AMap<AString, ACell>) block).get(MAX_CONCURRENCY);
			if (v instanceof CVMLong n) return (int) n.longValue();
		}
		return DEFAULT_SCHEDULER_MAX_CONCURRENCY;
	}

	private boolean schedulerBool(AString key) {
		ACell block = config.get(SCHEDULER);
		if (!(block instanceof AMap)) return false;
		@SuppressWarnings("unchecked")
		ACell v = ((AMap<AString, ACell>) block).get(key);
		return (v != null) && RT.bool(v);
	}
}
