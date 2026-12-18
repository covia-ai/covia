package covia.venue.api;

import static covia.venue.server.VenueRouteFeature.COVIA_MCP;

import static convex.restapi.mcp.McpProtocol.*;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.ContentTypes;
import convex.core.json.schema.JsonSchema;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.MapEntry;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.json.JSONReader;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.core.util.Utils;
import convex.restapi.handler.RequestBody;
import convex.restapi.mcp.McpProtocol;
import convex.restapi.mcp.McpServer;
import convex.restapi.mcp.McpSession;
import convex.restapi.mcp.SseConnection;
import covia.api.Fields;
import covia.exception.FaultException;
import covia.grid.Job;
import covia.grid.Venue;
import covia.venue.Engine;
import covia.venue.JobManager;
import covia.venue.LocalVenue;
import covia.venue.RequestContext;
import covia.venue.server.AuthMiddleware;
import covia.venue.server.RelayedRequests;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import jakarta.servlet.http.HttpServletResponse;

/**
 * MCP server on top of a Covia Venue.
 *
 * <p>Extends {@link McpServer} for protocol handling (POST dispatch, batching,
 * notifications, .well-known) and overrides tool listing and execution to
 * use the venue's dynamic adapter/asset registry.</p>
 *
 * <p>Adds SSE session handling for server-to-client job notifications.</p>
 *
 * <h3>How long a tool call waits</h3>
 * <p>MCP leaves timeouts to the sender of a request: the client stops waiting
 * when it chooses and says so with {@code notifications/cancelled}, and a
 * dropped connection is not a cancellation (Lifecycle → Timeouts; Transports →
 * Streamable HTTP). So the venue waits for a tool's job as long as the caller
 * does, within limits that keep waiting from being a way to tie the venue
 * up:</p>
 * <ul>
 *   <li>a ceiling, {@code mcp.toolCallTimeout} (ms, default an hour) for an
 *       authenticated caller and {@code mcp.anonymousToolCallTimeout} (default
 *       two minutes) for an anonymous one. Past it the call ends with the id of
 *       a recorded job (the call's own, or a mirror of an unrecorded read-only
 *       call), so the result can still be collected through the Job tools;
 *       the job itself runs on.</li>
 *   <li>at most {@code mcp.maxConcurrentToolCalls} (default 16) calls in
 *       progress per caller.</li>
 *   <li>when the client accepts {@code text/event-stream}, a call still running
 *       after {@code mcp.keepAliveInterval} (ms, default 15 s) is answered as an
 *       SSE stream that carries a progress notification (with the request's
 *       {@code progressToken}) or a comment at that interval, so a caller that
 *       has gone is noticed and no longer waited for.</li>
 * </ul>
 */
public class MCP extends McpServer {

	public static final Logger log = LoggerFactory.getLogger(MCP.class);
	/** Guidance accompanying the local handle of a tool call still running. */
	public static final String COLLECT_RUNNING_JOB =
		"Use an advertised Job-result or Job-status tool with {\"id\": \"%s\"} on this venue (omit venue). "
		+ "This is the local call's Job ID. Do not resubmit the original operation just because this wait ended.";
	public static final String NO_COLLECTABLE_JOB = "It left no job to collect the result from.";

	/** Tool metadata key for the operation reference used by this venue's dispatcher. */
	public static final AString TOOL_OPERATION = Strings.intern("ai.covia/operation");
	private static final AString K_META = Strings.intern("_meta");

	private final Venue venue;

	/** The longest an authenticated caller's tool call waits before it is given the job to collect instead. */
	private final long toolCallTimeoutMs;

	/** The same for an anonymous caller, on a venue that admits them. */
	private final long anonymousToolCallTimeoutMs;

	/** How often a long call's SSE stream shows the caller it is still being worked on. */
	private final long keepAliveMs;

	/** Tool calls one caller may have in progress at once. */
	private final int maxConcurrentToolCalls;

	/** Tool calls in progress, by caller. */
	private final ConcurrentHashMap<AString, AtomicInteger> callsInFlight = new ConcurrentHashMap<>();

	/** Calls a {@code notifications/cancelled} may cancel, by {@link #cancelKey}. */
	private final ConcurrentHashMap<String, CompletableFuture<ACell>> cancellable = new ConcurrentHashMap<>();

	/** Completes when {@link #close()} begins, so calls still waiting end at once. */
	private final CompletableFuture<Void> closed = new CompletableFuture<>();

	/** Every anonymous caller counts as one caller for {@link #maxConcurrentToolCalls}. */
	private static final AString ANONYMOUS = Strings.intern("anonymous");

	/** Active MCP sessions, keyed by session ID */
	private final ConcurrentHashMap<String, McpSession> sessions = new ConcurrentHashMap<>();

	/**
	 * Authenticated principal that created each MCP session. A session ID is
	 * routing state, not a bearer credential: subsequent GET/DELETE requests
	 * must still be made by the same caller that initialized the session.
	 */
	private final ConcurrentHashMap<String, AString> sessionOwners = new ConcurrentHashMap<>();

	/** Set once {@link #close()} begins: new streams are refused and open ones end. */
	private volatile boolean closing;

	/** SSE stream handlers currently blocked in {@link #handleMcpGet}. */
	private final AtomicInteger activeStreams = new AtomicInteger();

	/**
	 * Default allowlist of adapter-name groups exposed via MCP. Operations
	 * outside these groups are presumed to be venue-internal utilities (HTTP,
	 * JSON, schema, LLM providers, etc.) — useful inside orchestrations
	 * running on the venue, but external agents can supply equivalents.
	 *
	 * <p>Pass {@code mcp.includeAdapters: ["*"]} to expose everything, or
	 * an explicit list to override the default.</p>
	 */
	private static final java.util.Set<String> DEFAULT_INCLUDE_ADAPTERS =
		java.util.Set.of("covia", "grid", "job", "asset", "secret", "agent", "skills");

	/** Wildcard token in {@code includeAdapters} meaning "expose all groups". */
	private static final String INCLUDE_ALL = "*";

	/** What failed, when the venue fails handling an MCP tool call: the tool's name follows. */
	public static final String TOOL_CALL = "MCP tool call %s";

	/**
	 * Adapter-name groups (the path segment under {@code v/ops/}) eligible
	 * for MCP exposure. Read from {@code mcp.includeAdapters} at construction;
	 * defaults to {@link #DEFAULT_INCLUDE_ADAPTERS}.
	 */
	private final java.util.Set<String> includedAdapters;

	/**
	 * Path prefixes whose operations are eligible for MCP exposure. Defaults
	 * to {@code ["v/ops/"]}; configurable via {@code mcp.includePathPrefixes}.
	 * Test harnesses may add {@code "v/test/ops/"} to surface test operations.
	 */
	private final java.util.List<String> includePathPrefixes;

	/** Effective MCP transport authentication policy. Discovery stays public. */
	private final boolean authRequired;

	/** Optional allowlist applied after bearer authentication. */
	private final java.util.Set<String> allowedDids;

	/**
	 * Registry of MCP-exposed tools: sanitised MCP tool name → op reference path
	 * (e.g. {@code "v/ops/json/merge"}). Listing walks this map; tool calls
	 * route through it via {@code engine.jobs().runToolOperation(opRef, ...)}.
	 *
	 * <p>Built lazily on first access — MCP is constructed before
	 * {@code addDemoAssets} populates adapter catalogs, so eager construction
	 * would always see an empty engine. Rebuilt whenever the engine's adapter
	 * set changes ({@link Engine#adapterRegistryVersion()}): adapters enabled,
	 * disabled, loaded or unloaded at runtime appear in / vanish from
	 * {@code tools/list} without a restart.</p>
	 */
	private volatile java.util.Map<AString, AString> toolRegistry;

	/** Adapter-set version the current {@link #toolRegistry} was built from. */
	private volatile long toolRegistryVersion = -1;

	/** The MCP server of a venue, as its config's {@code mcp} block says. */
	public MCP(Engine engine) {
		this(new LocalVenue(engine), engine.config().getMCPConfig());
	}

	public MCP(Venue venue, AMap<AString, ACell> mcpConfig) {
		super(buildServerInfo(venue, mcpConfig));
		this.venue = venue;
		this.includedAdapters = readIncludedAdapters(mcpConfig);
		this.includePathPrefixes = readIncludePathPrefixes(mcpConfig);
		this.authRequired = engine().config().isMCPAuthRequired();
		this.allowedDids = engine().config().getMCPAllowedDids();
		this.toolCallTimeoutMs = readPositive(mcpConfig, "toolCallTimeout", 3_600_000);
		this.anonymousToolCallTimeoutMs = readPositive(mcpConfig, "anonymousToolCallTimeout", 120_000);
		this.keepAliveMs = readPositive(mcpConfig, "keepAliveInterval", 15_000);
		this.maxConcurrentToolCalls = (int) readPositive(mcpConfig, "maxConcurrentToolCalls", 16);
	}

	/** A positive whole number from the MCP config, else the default. */
	private static long readPositive(AMap<AString, ACell> mcpConfig, String key, long dflt) {
		ACell raw = (mcpConfig == null) ? null : mcpConfig.get(Strings.create(key));
		return (raw instanceof convex.core.data.prim.CVMLong l && l.longValue() > 0) ? l.longValue() : dflt;
	}

	private static java.util.List<String> readIncludePathPrefixes(AMap<AString, ACell> mcpConfig) {
		if (mcpConfig != null) {
			ACell raw = mcpConfig.get(Strings.create("includePathPrefixes"));
			if (raw instanceof AVector<?> vec && vec.count() > 0) {
				java.util.List<String> list = new java.util.ArrayList<>();
				for (long i = 0; i < vec.count(); i++) {
					ACell entry = vec.get(i);
					if (entry instanceof AString s) list.add(s.toString());
				}
				return java.util.Collections.unmodifiableList(list);
			}
		}
		return java.util.List.of("v/ops/");
	}

	/** Returns the tool registry, building it on first access. */
	private java.util.Map<AString, AString> registry() {
		java.util.Map<AString, AString> r = toolRegistry;
		long version = engine().adapterRegistryVersion();
		if (r != null && toolRegistryVersion == version) return r;
		synchronized (this) {
			if (toolRegistry == null || toolRegistryVersion != version) {
				toolRegistry = buildToolRegistry(engine(), includePathPrefixes, includedAdapters);
				toolRegistryVersion = version;
			}
			return toolRegistry;
		}
	}

	private static java.util.Set<String> readIncludedAdapters(AMap<AString, ACell> mcpConfig) {
		if (mcpConfig != null) {
			ACell raw = mcpConfig.get(Strings.create("includeAdapters"));
			if (raw instanceof AVector<?> vec && vec.count() > 0) {
				java.util.Set<String> set = new java.util.HashSet<>();
				for (long i = 0; i < vec.count(); i++) {
					ACell entry = vec.get(i);
					if (entry instanceof AString s) set.add(s.toString());
				}
				return java.util.Collections.unmodifiableSet(set);
			}
		}
		return DEFAULT_INCLUDE_ADAPTERS;
	}

	/**
	 * Build the MCP tool registry by walking all adapters' catalog entries.
	 * Includes only paths matching one of {@code includePathPrefixes} (default
	 * {@code v/ops/}). The first segment after the matched prefix is the
	 * adapter-name group, filtered against {@code includedAdapters}.
	 */
	private static java.util.Map<AString, AString> buildToolRegistry(
			Engine engine,
			java.util.List<String> includePathPrefixes,
			java.util.Set<String> includedAdapters) {
		boolean includeAll = includedAdapters.contains(INCLUDE_ALL);
		java.util.LinkedHashMap<AString, AString> reg = new java.util.LinkedHashMap<>();
		for (String adapterName : engine.getAdapterNames()) {
			var adapter = engine.getAdapter(adapterName);
			if (adapter == null) continue;
			for (var entry : adapter.pendingCatalogEntries.entrySet()) {
				String path = entry.getKey();
				String matched = matchingPrefix(path, includePathPrefixes);
				if (matched == null) continue;
				// Path shape: <prefix><group>/<op...>; group is the allowlist key
				String tail = path.substring(matched.length());
				int slash = tail.indexOf('/');
				String group = (slash >= 0) ? tail.substring(0, slash) : tail;
				if (!includeAll && !includedAdapters.contains(group)) continue;

				AMap<AString, ACell> meta = adapter.installedMetadata(entry.getValue());
				if (meta == null) continue;
				try {
					AString toolName = mcpToolNameFor(meta);
					if (toolName == null) continue;
					if (reg.putIfAbsent(toolName, Strings.create(path)) != null) {
						log.warn("Duplicate MCP tool name '{}' — keeping first registration; ignoring {}",
							toolName, path);
					}
				} catch (Exception e) {
					log.warn("Failed to register MCP tool from {}: {}", path, e.getMessage());
				}
			}
		}
		log.info("MCP tool registry built: {} tools (prefixes: {}, included groups: {})",
			reg.size(), includePathPrefixes, includeAll ? "ALL" : includedAdapters);
		return java.util.Collections.unmodifiableMap(reg);
	}

	private static String matchingPrefix(String path, java.util.List<String> prefixes) {
		for (String p : prefixes) if (path.startsWith(p)) return p;
		return null;
	}

	/**
	 * Derive the MCP tool name from operation metadata. Prefers the explicit
	 * {@code operation.toolName}, falling back to a sanitised
	 * {@code operation.adapter}. Returns null if neither is present and the
	 * operation is therefore not exposable.
	 */
	private static AString mcpToolNameFor(AMap<AString, ACell> meta) {
		AMap<AString, ACell> op = RT.ensureMap(RT.getIn(meta, Fields.OPERATION));
		if (op == null) return null;
		AString toolName = RT.ensureString(op.get(Fields.TOOL_NAME));
		if (toolName != null) return sanitiseToolName(toolName);
		return sanitiseToolName(RT.ensureString(op.get(Fields.ADAPTER)));
	}

	private static AMap<AString, ACell> buildServerInfo(Venue venue, AMap<AString, ACell> mcpConfig) {
		AMap<AString, ACell> serverInfo = RT.getIn(mcpConfig, "serverInfo");
		if (serverInfo == null) {
			Engine engine = ((LocalVenue) venue).getEngine();
			serverInfo = Maps.of(
				"name", "covia-grid-mcp",
				"title", engine.getName(),
				"version", Utils.getVersion()
			);
		}
		return serverInfo;
	}

	protected Engine engine() {
		return ((LocalVenue) venue).getEngine();
	}

	// ==================== Route registration ====================

	@Override
	public void addRoutes(RoutesConfig routes) {
		// Keep the MCP library's transport behaviour while owning discovery so
		// Covia can publish its authentication policy. Well-known metadata is a
		// public bootstrap surface; authentication applies only to /mcp.
		routes.before("/mcp", this::validateMcpOrigin);
		routes.post("/mcp", this::handlePost, COVIA_MCP);
		routes.get("/.well-known/mcp", this::handleWellKnown);
		routes.get("/.well-known/oauth-protected-resource/mcp",
			this::handleProtectedResourceMetadata);

		// SSE session routes
		routes.get("/mcp", this::handleMcpGet, COVIA_MCP);
		routes.delete("/mcp", this::handleMcpDelete, COVIA_MCP);
	}

	private void validateMcpOrigin(Context ctx) {
		String origin = ctx.header("Origin");
		if (origin != null && !isOriginAllowed(origin)) {
			throw new io.javalin.http.ForbiddenResponse("Forbidden: invalid origin");
		}
	}

	/**
	 * Public MCP server discovery. The base fields preserve the Convex MCP
	 * library's discovery shape. Covia-specific authentication information is
	 * namespaced in {@code _meta}, following MCP's extension convention.
	 */
	private void handleWellKnown(Context ctx) {
		String resource = mcpResource(ctx);
		AMap<AString, ACell> authentication = coviaAuthenticationMetadata(ctx);
		AMap<AString, ACell> result = Maps.of(
			"mcp_version", "1.0",
			"server_url", resource,
			"description", getServerInfo().get(Strings.create("title")),
			"endpoint", Maps.of("path", "/mcp", "transport", "streamable-http"),
			"_meta", Maps.of("ai.covia/authentication", authentication)
		);
		ctx.contentType(ContentTypes.JSON);
		ctx.result(JSON.print(result).toString());
	}

	/**
	 * RFC 9728 protected-resource metadata for the path-specific MCP resource.
	 *
	 * <p>Covia bearer tokens are DID/UCAN JWTs rather than OAuth access tokens,
	 * so no fictional OAuth authorisation server is advertised. RFC 9728 permits
	 * additional metadata and requires clients to ignore unknown members; the
	 * Covia profile is therefore carried in a namespaced {@code _meta} member.
	 * A future OAuth bridge can add the standard {@code authorization_servers}
	 * member without changing this endpoint.</p>
	 */
	private void handleProtectedResourceMetadata(Context ctx) {
		AMap<AString, ACell> result = Maps.of(
			"resource", mcpResource(ctx),
			"resource_name", engine().getName(),
			"bearer_methods_supported", Vectors.of("header"),
			"_meta", Maps.of("ai.covia/authentication", coviaAuthenticationMetadata(ctx))
		);
		// When the venue runs its own OAuth authorization server (auth.oauth.provider),
		// name it the standard RFC 9728 way so a metadata-driven client (MCP) can begin
		// the authorization-code flow instead of needing a pre-issued Covia bearer.
		covia.venue.auth.OAuthProvider provider = covia.venue.auth.OAuthProvider.from(engine());
		if (provider != null) {
			result = result.assoc(convex.core.data.Strings.intern("authorization_servers"),
				Vectors.of(convex.core.data.Strings.create(provider.issuer(ctx))));
		}
		ctx.contentType(ContentTypes.JSON);
		ctx.result(JSON.print(result).toString());
	}

	private AMap<AString, ACell> coviaAuthenticationMetadata(Context ctx) {
		return Maps.of(
			"required", authRequired,
			"scheme", "Bearer",
			"bearer_token_profiles",
				Vectors.of("ucan-jwt", "self-issued-did-jwt", "venue-session-jwt", "mcp-token"),
			"caller_identity", "DID",
			"did_allowlist", !allowedDids.isEmpty(),
			"protected_resource_metadata", protectedResourceMetadata(ctx)
		);
	}

	private String mcpResource(Context ctx) {
		return ACoviaAPI.getExternalBaseUrl(ctx, null, engine().config().getTrustedProxies()) + "/mcp";
	}

	private String protectedResourceMetadata(Context ctx) {
		return ACoviaAPI.getExternalBaseUrl(ctx, null, engine().config().getTrustedProxies())
			+ "/.well-known/oauth-protected-resource/mcp";
	}

	// ==================== Tool listing (dynamic, from adapters) ====================

	@Override
	protected final AMap<AString, ACell> listTools() {
		Context ctx = McpServer.getCurrentContext();
		AMap<AString, ACell> token = AuthMiddleware.getToken(ctx);
		if (token != null) {
			AVector<AMap<AString, ACell>> toolsVector = Vectors.empty();
			for (var entry : tokenTools(token).entrySet()) {
				TokenTool tool = entry.getValue();
				AMap<AString, ACell> built = buildToolEntry(entry.getKey(), tool.operation().meta());
				if (built == null) continue;
				if (tool.description() != null) built = built.assoc(Fields.DESCRIPTION, tool.description());
				toolsVector = toolsVector.conj(built.assoc(K_META, Maps.of(TOOL_OPERATION, tool.opRef())));
			}
			return Maps.of("tools", toolsVector);
		}
		return Maps.of("tools", tools(ctx));
	}

	/**
	 * The tools offered to a caller, as {@code tools/list} describes them: the
	 * venue's operations that the config exposes. A subclass that answers other
	 * tools in {@link #callTool(ToolCall)} lists them here. Not asked for a
	 * request with an access token, which is offered what the token lists.
	 *
	 * @param ctx the request, or null for a call made without one
	 */
	protected AVector<AMap<AString, ACell>> tools(Context ctx) {
		AVector<AMap<AString, ACell>> toolsVector = Vectors.empty();
		for (var entry : registry().entrySet()) {
			AString toolName = entry.getKey();
			AString opRef = entry.getValue();
			try {
				AMap<AString, ACell> meta = engine().resolveAsset(opRef).meta();
				AMap<AString, ACell> tool = buildToolEntry(toolName, meta);
				if (tool != null) toolsVector = toolsVector.conj(
					tool.assoc(K_META, Maps.of(TOOL_OPERATION, opRef)));
			} catch (Exception e) {
				log.warn("Error resolving registered MCP tool {} ({}): {}",
					toolName, opRef, e.getMessage());
			}
		}
		return toolsVector;
	}

	/** Why a request through an MCP token may not present UCANs. */
	public static final String UCANS_WITH_TOKEN = "A request through an MCP token presents no UCANs: the token's caps are all it acts with";

	/**
	 * A tool an MCP token offers: its operation reference, the definition the
	 * token's issuer reads for it, and the description it is given, if any.
	 */
	private record TokenTool(AString opRef, covia.grid.Operation operation, AString description) {}

	/**
	 * The tools access token {@code reference} offers here, by MCP name, as an
	 * agent's tool palette names them: those its MCP entry lists
	 * ({@link covia.adapter.McpAccess}). Each definition is read with the
	 * issuer's authority as it stands, as an agent's runtime reads its tools; a
	 * tool the issuer can no longer read, or that no longer resolves, is left
	 * out. The calls themselves act with the token's authority.
	 */
	private java.util.LinkedHashMap<AString, TokenTool> tokenTools(AMap<AString, ACell> reference) {
		java.util.LinkedHashMap<AString, TokenTool> tools = new java.util.LinkedHashMap<>();
		covia.adapter.token.AccessToken token = engine().resolveToken(reference);
		covia.adapter.McpAccess access = (token == null) ? null
			: token.access(covia.adapter.MCPAdapter.ACCESS_POINT, covia.adapter.McpAccess::new);
		if (access == null) return tools;
		RequestContext issuer = engine().context(token.owner(), token.issuer());
		for (ACell entry : access.tools()) {
			try {
				AString[] parsed = covia.adapter.agent.ToolPalette.parseConfigToolEntry(entry);
				String name = (parsed == null) ? null : covia.adapter.agent.ToolPalette.localToolName(engine(), issuer, entry);
				if (name == null) continue;
				covia.grid.Operation operation = engine().jobs().resolveOperation(parsed[0], issuer);
				tools.putIfAbsent(Strings.create(name), new TokenTool(parsed[0], operation, parsed[2]));
			} catch (RuntimeException e) {
				log.debug("MCP token {} leaves out a tool it cannot offer now: {}", token.name(), e.getMessage());
			}
		}
		return tools;
	}

	/**
	 * Get MCP tools from a specific adapter's installed assets.
	 */
	public AVector<AMap<AString, ACell>> listTools(covia.adapter.AAdapter adapter) {
		AVector<AMap<AString, ACell>> toolsVector = Vectors.empty();
		try {
			Index<Hash, AString> installedAssets = adapter.getInstalledAssets();
			int n = installedAssets.size();
			for (int i = 0; i < n; i++) {
				try {
					AMap<AString, ACell> meta = adapter.installedMetadata(installedAssets.entryAt(i).getKey());
					AMap<AString, ACell> mcpTool = checkTool(meta);
					if (mcpTool != null) {
						toolsVector = toolsVector.conj(mcpTool);
					}
				} catch (Exception e) {
					log.warn("Error processing asset from adapter " + adapter.getName(), e);
				}
			}
		} catch (Exception e) {
			log.warn("Error getting installed assets from adapter " + adapter.getName(), e);
		}
		return toolsVector;
	}

	// ==================== Tool execution (job-based) ====================

	/**
	 * Coerces JSON-string arguments to their declared object/array shape.
	 *
	 * <p>Some MCP clients (notably Claude) serialise nested object or array
	 * arguments as JSON strings rather than the structured types declared
	 * in the tool's input schema. For each top-level argument whose schema
	 * declares a single {@code type} of {@code "object"} or {@code "array"},
	 * if the supplied value is an {@link AString} that parses as JSON of the
	 * matching shape, replace it with the parsed value.
	 *
	 * <p>Multi-type or untyped schemas (e.g. {@code grid_run.input}, any JSON
	 * value) are left untouched — string is a valid member of that type set,
	 * so coercing would change semantics. Such values reach the operation
	 * verbatim; this boundary is the only place a string is turned into an
	 * object, and only because the MCP tool schema says nothing else is valid.
	 *
	 * <p>Returns the original arguments cell unchanged if no coercion is
	 * needed, the schema is unavailable, or anything fails.
	 */
	@SuppressWarnings("unchecked")
	private ACell coerceJsonStringArgs(ACell arguments, AString opRef) {
		if (!(arguments instanceof AMap<?, ?>)) return arguments;
		AMap<AString, ACell> argMap = (AMap<AString, ACell>) arguments;
		AMap<AString, ACell> meta;
		try {
			meta = engine().resolveAsset(opRef).meta();
		} catch (Exception e) {
			return arguments;
		}
		if (meta == null) return arguments;

		AMap<AString, ACell> properties = RT.ensureMap(RT.getIn(meta, Fields.OPERATION, Fields.INPUT, Fields.PROPERTIES));
		if (properties == null) return arguments;

		AMap<AString, ACell> result = argMap;
		long n = argMap.count();
		for (long i = 0; i < n; i++) {
			MapEntry<AString, ACell> entry = (MapEntry<AString, ACell>) argMap.entryAt(i);
			ACell value = entry.getValue();
			if (!(value instanceof AString s)) continue;

			AMap<AString, ACell> propSchema = RT.ensureMap(properties.get(entry.getKey()));
			if (propSchema == null) continue;

			ACell typeCell = propSchema.get(Fields.TYPE);
			if (!(typeCell instanceof AString typeStr)) continue;

			String type = typeStr.toString();
			if (!"object".equals(type) && !"array".equals(type)) continue;

			ACell parsed = tryParseJson(s);
			if (parsed == null) continue;
			if ("object".equals(type) && !(parsed instanceof AMap)) continue;
			if ("array".equals(type) && !(parsed instanceof AVector)) continue;

			result = result.assoc(entry.getKey(), parsed);
		}
		return result;
	}

	private static ACell tryParseJson(AString s) {
		String str = s.toString();
		if (str.isEmpty()) return null;
		char c = str.charAt(0);
		if (c != '{' && c != '[') return null;
		try {
			return JSON.parse(str);
		} catch (Exception e) {
			return null;
		}
	}

	// ==================== POST: tool calls that wait, and cancellation ====================

	/**
	 * A single {@code tools/call} is answered here, so that a long one can
	 * become an SSE stream; so is {@code notifications/cancelled}, which the
	 * base only acknowledges. Everything else, batches included, is the base's.
	 */
	@Override
	protected void handlePost(Context ctx) {
		AMap<?, ?> request = singleRequest(ctx);
		if (request != null) {
			String method = getMethodName(request);
			if (isNotification(request)) {
				if ("notifications/cancelled".equals(method)) {
					cancelled(ctx, request);
					ctx.status(202).contentType(ContentTypes.JSON);
					return;
				}
			} else if ("tools/call".equals(method)) {
				streamedToolCall(ctx, request);
				return;
			}
		}
		super.handlePost(ctx);
	}

	/** The body if it is one JSON-RPC object; a batch, or anything unreadable, is left to the base. */
	private AMap<?, ?> singleRequest(Context ctx) {
		try {
			// Javalin keeps this copy, bounded by its maxRequestSize, and the base reads it again from there
			ACell body = JSONReader.read(new java.io.ByteArrayInputStream(ctx.bodyAsBytes()));
			return (body instanceof AMap<?, ?> map) ? map : null;
		} catch (Exception e) {
			return null;
		}
	}

	private void streamedToolCall(Context ctx, AMap<?, ?> request) {
		ACell id = request.get(FIELD_ID);
		ACell params = request.get(FIELD_PARAMS);
		String accept = ctx.header("Accept");
		ToolStream stream = (accept != null && accept.contains("text/event-stream"))
			? new ToolStream(ctx, RT.getIn(params, "_meta", "progressToken")) : null;
		AMap<AString, ACell> response = callTool(params, ctx, stream, id);
		if (response == null) return; // the caller left; its job runs on
		response = maybeAttachId(response, id);
		if (stream != null && stream.started()) {
			stream.send(response);
		} else {
			// As the base answers: JSON unless the client takes nothing but SSE.
			McpProtocol.sendResponse(ctx, response, acceptsEventStream(ctx));
		}
	}

	/** Cancels the caller's own call that a {@code notifications/cancelled} names, if it is still waiting. */
	private void cancelled(Context ctx, AMap<?, ?> notification) {
		ACell requestId = RT.getIn(notification.get(FIELD_PARAMS), "requestId");
		if (requestId == null) return;
		CompletableFuture<ACell> call = cancellable.get(cancelKey(callerKey(ctx), ctx, requestId));
		if (call != null) call.cancel(true); // and its job with it
	}

	/** A call is the caller's, in its MCP session, by its request id. */
	private static String cancelKey(AString caller, Context ctx, ACell requestId) {
		return caller + " " + ctx.header(HEADER_SESSION_ID) + " " + JSON.print(requestId);
	}

	/**
	 * Whether the request presented a credential. An unauthenticated one is
	 * still given the venue's public DID as its caller, so the DID alone does
	 * not say.
	 */
	private static boolean authenticated(Context ctx) {
		return ctx != null && AuthMiddleware.getAuthenticatedIdentity(ctx) != null;
	}

	/**
	 * The caller a request counts against: the MCP token it presented, so two
	 * tokens of one owner never share a limit or a session; else its DID if
	 * authenticated; else the one anonymous caller.
	 */
	private static AString callerKey(Context ctx) {
		AMap<AString, ACell> token = AuthMiddleware.getToken(ctx);
		if (token != null) return Strings.create("mcp-token " + token.get(Fields.ID));
		AString did = authenticated(ctx) ? AuthMiddleware.getCallerDID(ctx) : null;
		return (did != null) ? did : ANONYMOUS;
	}

	@Override
	protected final AMap<AString, ACell> toolCall(ACell paramsCell) {
		// A call in a batch: answered in the batch's response, so it cannot stream.
		return callTool(paramsCell, McpServer.getCurrentContext(), null, null);
	}

	/** One call of a tool, whether it came alone or in a batch. */
	public static final class ToolCall {
		private final AMap<AString, ACell> params;
		private final Context ctx;
		private final ToolStream stream;
		private final ACell requestId;

		private ToolCall(AMap<AString, ACell> params, Context ctx, ToolStream stream, ACell requestId) {
			this.params = params;
			this.ctx = ctx;
			this.stream = stream;
			this.requestId = requestId;
		}

		/** The tool's name as the caller gave it, or null when it gave none. */
		public AString name() { return RT.ensureString(params.get(Fields.NAME)); }

		/** What the caller gave the tool, or null. */
		public ACell arguments() { return params.get(Fields.ARGUMENTS); }

		/** The caller, as it may act now. */
		public RequestContext caller() { return AuthMiddleware.callerContext(ctx); }

		/** The request it came in, or null for a call made without one. */
		public Context request() { return ctx; }
	}

	/**
	 * Answers a tool call: a result or an error as {@link McpProtocol} makes
	 * them. The venue's own runs the operation the tool names. A subclass
	 * answers its own tools here and passes the rest to this one, or answers
	 * all of them to replace the venue's. The caller has signed in, where the
	 * venue requires it. Not asked about a request with an access token, which
	 * reaches only the operations that token lists.
	 *
	 * @throws Exception reported to the caller as this venue's fault, by its type
	 *         alone, unless it is one a caller can act on
	 */
	protected AMap<AString, ACell> callTool(ToolCall call) throws Exception {
		return callOperation(call);
	}

	private AMap<AString, ACell> callTool(ACell paramsCell, Context ctx, ToolStream stream, ACell requestId) {
		AMap<AString, ACell> params = RT.ensureMap(paramsCell);
		if (params == null) return protocolError(-32602, "params must be an object");
		ToolCall call = new ToolCall(params, ctx, stream, requestId);
		try {
			return (AuthMiddleware.getToken(ctx) == null) ? callTool(call) : callOperation(call);
		} catch (Exception e) {
			// A failure is reported where it happened; anything not yet reported
			// is the venue's own in handling the tool call, logged here and named
			// only by its type
			return toolError(FaultException.within(
				TOOL_CALL.formatted(call.name()), FaultException.VENUE, e).getMessage());
		}
	}

	/**
	 * Runs a tool's operation and waits for it as long as the caller does (see
	 * the class notes). Null when the caller has gone, so there is nothing to
	 * answer.
	 */
	private AMap<AString, ACell> callOperation(ToolCall call) throws Exception {
		Context ctx = call.ctx;
		AString toolName = call.name();
		// A request through an MCP token reaches only the tools that token offers
		AMap<AString, ACell> token = AuthMiddleware.getToken(ctx);
		TokenTool bound = (token == null || toolName == null) ? null : tokenTools(token).get(toolName);
		AString opRef = (token != null) ? ((bound == null) ? null : bound.opRef())
			: (toolName != null) ? registry().get(sanitiseToolName(toolName)) : null;
		ACell arguments = call.arguments();
		if (opRef != null) {
			RequestContext rctx = AuthMiddleware.callerContext(ctx);

			// Authentication selected the caller before dispatch. The `ucans`
			// argument carries additive grants only.
			AVector<ACell> ucans = AuthMiddleware.bodyUcans(arguments);
			if (token != null && ucans != null) return toolError(UCANS_WITH_TOKEN);
			rctx = engine().withTransportGrants(rctx, ucans);
			// `ucans` is transport authority, not operation input. Never let
			// raw proof JWTs enter durable Job records, adapter logs, or agent
			// timelines merely because MCP carries them inside tool arguments.
			if (ucans != null && arguments instanceof AMap<?, ?> map) {
				@SuppressWarnings("unchecked")
				AMap<AString, ACell> argMap = (AMap<AString, ACell>) map;
				arguments = argMap.dissoc(Fields.UCANS);
			}

			if (engine().config().isFixMcpStrings()) {
				arguments = coerceJsonStringArgs(arguments, opRef);
			}

			AString caller = callerKey(ctx);
			AtomicInteger inFlight = callsInFlight.computeIfAbsent(caller, k -> new AtomicInteger());
			if (inFlight.incrementAndGet() > maxConcurrentToolCalls) {
				inFlight.decrementAndGet();
				return toolError("Too many tool calls in progress (at most " + maxConcurrentToolCalls
					+ " at once); wait for one to finish");
			}
			String cancelKey = (call.requestId == null || ctx == null) ? null : cancelKey(caller, ctx, call.requestId);
			JobManager.Run run = null;
			try {
				run = (bound != null)
					? engine().jobs().startToolOperation(opRef, bound.operation(), arguments, rctx)
					: engine().jobs().startToolOperation(opRef, arguments, rctx);
				if (cancelKey != null) cancellable.put(cancelKey, run.result());
				return await(run, waitMs(ctx), call.stream);
			} finally {
				inFlight.decrementAndGet();
				if (cancelKey != null && run != null) cancellable.remove(cancelKey, run.result());
			}
		} else {
			return protocolError(-32602, "Unknown tool: " + toolName);
		}
	}

	/** How long a tool's result is waited for: no longer than the caller of a relayed request does. */
	private long waitMs(Context ctx) {
		long limit = authenticated(ctx) ? toolCallTimeoutMs : anonymousToolCallTimeoutMs;
		Long relayed = RelayedRequests.waitMillis(ctx);
		return (relayed == null) ? limit : Math.min(limit, relayed);
	}

	/**
	 * Waits for a tool's result for up to {@code limitMs}, keeping a stream
	 * alive meanwhile. Null if the caller goes; past the limit, or when the
	 * venue closes, the job to collect the result from instead.
	 */
	private AMap<AString, ACell> await(JobManager.Run run, long limitMs, ToolStream stream) throws InterruptedException {
		CompletableFuture<ACell> result = run.result();
		CompletableFuture<Object> resultOrClose = CompletableFuture.anyOf(result, closed);
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs);
		while (!result.isDone()) {
			long left = deadline - System.nanoTime();
			if (left <= 0) return stillRunning(recordedJob(run), "it has not finished within " + limitMs / 1000 + "s");
			try {
				resultOrClose.get(Math.min(left, TimeUnit.MILLISECONDS.toNanos(keepAliveMs)), TimeUnit.NANOSECONDS);
			} catch (TimeoutException e) {
				if (stream != null && !stream.keepAlive(doing(run))) return null;
				continue;
			} catch (ExecutionException | java.util.concurrent.CancellationException e) {
				// the result failed or was cancelled: reported below
			}
			// Nothing new is written while the venue closes: an unrecorded call leaves no job
			if (!result.isDone()) return stillRunning((run.job() != null && run.job().isRecorded()) ? run.job() : null,
				"the venue is shutting down");
		}
		try {
			// Scalar (non-map) results render as an MCP text result in the
			// protocol layer (Convex 0.8.9) — no covia-side wrapping needed.
			return toolSuccess(result.join());
		} catch (java.util.concurrent.CancellationException e) {
			return toolError("Cancelled");
		} catch (java.util.concurrent.CompletionException e) {
			// The operation's outcome, which its job reported; a call refused
			// before it had a job is the caller's to report
			if (run.job() == null) throw e;
			return toolError(run.job().report(e).getMessage());
		}
	}

	/** What a running call's work is doing now, as its job's progress says; null when it says nothing. */
	private static String doing(JobManager.Run run) {
		return (run.job() == null) ? null : Job.progressMessage(run.job().getData().get(Fields.PROGRESS));
	}

	/**
	 * The recorded job a call that stopped waiting can be collected from: the
	 * call's own, or a mirror of an unrecorded one ({@link JobManager#mirror});
	 * null when there is none.
	 */
	private Job recordedJob(JobManager.Run run) {
		if (run.job() == null) return null;
		try {
			return engine().jobs().mirror(run.job());
		} catch (RuntimeException e) {
			log.warn("No job recorded for a tool call still running: {}", e.toString());
			return null;
		}
	}

	/** A call that stopped waiting, with where its result will be. */
	private static AMap<AString, ACell> stillRunning(Job job, String why) {
		Blob id = (job == null) ? null : job.getID();
		String message = "Still running: " + why + ". " + ((id == null)
			? NO_COLLECTABLE_JOB : COLLECT_RUNNING_JOB.formatted(id));
		return protocolResult(buildMcpResult(Maps.of("message", message, "status", "running", "id", id), true));
	}

	/** An exception's message, never null: a bare toolError(null) tells the caller nothing. */
	/**
	 * A long tool call's response as an SSE stream, opened only when the call
	 * outlasts one keep-alive interval, so a quick call is answered as before.
	 */
	private static final class ToolStream {
		private final Context ctx;
		private final ACell progressToken;
		private java.io.OutputStream out;
		private boolean gone;
		private long progress;

		ToolStream(Context ctx, ACell progressToken) {
			this.ctx = ctx;
			this.progressToken = progressToken;
		}

		boolean started() {
			return out != null && !gone;
		}

		/**
		 * A progress notification, if the caller asked for them, else a comment.
		 * It says what the work is doing — {@code doing}, the job's progress
		 * message, when there is one. False once the caller has gone.
		 */
		boolean keepAlive(String doing) {
			String message = (doing != null && !doing.isBlank()) ? doing : "Still working";
			return write((progressToken != null)
				? formatSseEvent(Maps.of("jsonrpc", "2.0", "method", "notifications/progress",
					"params", Maps.of("progressToken", progressToken, "progress", ++progress, "message", message)))
				: ": still working\n\n");
		}

		void send(AMap<AString, ACell> response) {
			write(formatSseEvent(response));
		}

		private boolean write(String event) {
			if (gone) return false;
			try {
				HttpServletResponse res = ctx.res();
				if (out == null) {
					res.setStatus(200);
					res.setContentType("text/event-stream");
					res.setCharacterEncoding("UTF-8");
					res.setHeader("Cache-Control", "no-cache");
					res.setHeader("X-Accel-Buffering", "no");
					out = res.getOutputStream();
				}
				out.write(event.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				out.flush();
				res.flushBuffer();
				return true;
			} catch (IOException | RuntimeException e) {
				gone = true;
				return false;
			}
		}
	}

	// ==================== Session creation on initialize ====================

	@Override
	protected AMap<AString, ACell> createResponse(AMap<?, ?> request) {
		AMap<AString, ACell> response = super.createResponse(request);
		// Create session on successful initialize
		String method = McpProtocol.getMethodName(request);
		if ("initialize".equals(method) && response.containsKey(FIELD_RESULT)) {
			McpSession session = new McpSession(UUID.randomUUID().toString());
			sessions.put(session.id, session);
			Context ctx = McpServer.getCurrentContext();
			if (ctx != null) {
				AString caller = sessionOwner(ctx);
				if (caller != null) sessionOwners.put(session.id, caller);
				ctx.header(HEADER_SESSION_ID, session.id);
			}
		}
		return response;
	}

	// ==================== Initialize (version negotiation) ====================

	private static final String LATEST_PROTOCOL_VERSION = "2025-06-18";

	@Override
	protected AMap<AString, ACell> buildInitializeResult(ACell params) {
		return Maps.of(
			"protocolVersion", negotiateProtocolVersion(params),
			"capabilities", Maps.of("tools", Maps.empty()),
			"serverInfo", getServerInfo()
		);
	}

	@Override
	protected String negotiateProtocolVersion(ACell params) {
		ACell clientVersion = RT.getIn(params, "protocolVersion");
		if (clientVersion instanceof AString cv) {
			String requested = cv.toString();
			if (requested.compareTo(LATEST_PROTOCOL_VERSION) < 0) {
				return requested;
			}
		}
		return LATEST_PROTOCOL_VERSION;
	}

	// ==================== SSE sessions ====================

	/**
	 * Ends every open SSE stream and refuses new ones. The venue calls this
	 * first in shutdown so the blocking GET handlers unwind — running their
	 * route after-hooks against a live engine — before the HTTP server, engine
	 * and store are released. Waits briefly for the handlers to unwind.
	 */
	public void close() {
		closing = true;
		closed.complete(null); // calls still waiting give their callers the job instead
		for (McpSession session : sessions.values()) session.close();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		while (activeStreams.get() > 0 && System.nanoTime() < deadline) {
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		int stragglers = activeStreams.get();
		if (stragglers > 0) log.warn("{} MCP stream(s) still open after close", stragglers);
	}

	/** SSE stream handlers currently blocked in {@link #handleMcpGet}. */
	int activeStreams() {
		return activeStreams.get();
	}

	/**
	 * GET /mcp — Open SSE stream for server-to-client messages.
	 */
	private void handleMcpGet(Context ctx) {
		String accept = ctx.header("Accept");
		if (accept == null || !accept.contains("text/event-stream")) {
			ctx.status(405);
			return;
		}

		String sessionId = ctx.header(HEADER_SESSION_ID);
		McpSession session = (sessionId != null) ? sessions.get(sessionId) : null;
		if (session == null || !sessionOwnedByCaller(ctx, sessionId)) {
			ctx.status(400);
			return;
		}
		if (closing) {
			ctx.status(503);
			return;
		}

		try {
			HttpServletResponse res = ctx.res();
			res.setContentType("text/event-stream");
			res.setCharacterEncoding("UTF-8");
			res.setHeader("Cache-Control", "no-cache");
			res.setHeader("X-Accel-Buffering", "no");
			res.flushBuffer();

			PrintWriter writer = res.getWriter();
			SseConnection conn = new SseConnection(writer);
			session.sseConnections.add(conn);
			activeStreams.incrementAndGet();
			try {
				// The request thread is held for the life of the stream. Waiting on
				// the connection rather than sleeping means close() ends the stream
				// at once, so this handler — and the route's after-hook — finishes
				// before the venue releases the engine and store.
				while (!closing && !conn.isClosed()) {
					writer.write(": keepalive\n\n");
					writer.flush();
					if (writer.checkError()) break;
					if (conn.awaitClosed(SSE_KEEPALIVE_MS, TimeUnit.MILLISECONDS)) break;
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				conn.close();
				session.sseConnections.remove(conn);
				if (session.sseConnections.isEmpty()) {
					session.clearWatches();
				}
				activeStreams.decrementAndGet();
			}
		} catch (IOException e) {
			log.debug("SSE connection setup failed", e);
		}
	}

	/**
	 * DELETE /mcp — Terminate an MCP session.
	 */
	private void handleMcpDelete(Context ctx) {
		String sessionId = ctx.header(HEADER_SESSION_ID);
		if (sessionId == null) {
			ctx.status(400);
			return;
		}
		if (!sessions.containsKey(sessionId) || !sessionOwnedByCaller(ctx, sessionId)) {
			ctx.status(404);
			return;
		}
		McpSession session = sessions.remove(sessionId);
		if (session == null) {
			ctx.status(404);
			return;
		}
		sessionOwners.remove(sessionId);
		session.close();
		ctx.status(200);
	}

	/** True only when the current authenticated/public principal, or MCP token, owns a session. */
	private boolean sessionOwnedByCaller(Context ctx, String sessionId) {
		if (sessionId == null) return false;
		AString owner = sessionOwners.get(sessionId);
		AString caller = sessionOwner(ctx);
		return owner != null && owner.equals(caller);
	}

	/** Who owns the sessions a request opens: the MCP token it presented, else its caller. */
	private static AString sessionOwner(Context ctx) {
		AMap<AString, ACell> token = AuthMiddleware.getToken(ctx);
		return (token != null) ? callerKey(ctx) : AuthMiddleware.getCallerDID(ctx);
	}

	// ==================== Tool metadata helpers ====================

	static AString sanitiseToolName(AString name) {
		if (name == null) return null;
		String s = name.toString();
		String sanitised = s.replace(':', '_').replace('/', '_');
		return Strings.create(sanitised);
	}

	/**
	 * Build an MCP tool entry from already-resolved tool name and op metadata.
	 * Returns null if the metadata has no map-form operation (e.g. is a
	 * string-ref template).
	 */
	AMap<AString, ACell> buildToolEntry(AString toolName, AMap<AString, ACell> meta) {
		AMap<AString, ACell> op = RT.ensureMap(RT.getIn(meta, Fields.OPERATION));
		if (op == null) return null;
		// MCP requires inputSchema on every tool; an op declaring none takes
		// an unconstrained object. Declared schemas pass through as written.
		// A Covia operation may take any JSON value, so an op whose declared
		// input is not an object is still advertised, best-effort — the
		// author was warned at install (AAdapter.warnIfInputIsNotAnObject),
		// and testToolSchemasValid keeps the shipped library object-typed.
		AMap<AString, ACell> declaredInput = RT.ensureMap(RT.getIn(op, Fields.INPUT));
		AMap<AString, ACell> inputSchema = (declaredInput != null)
			? prepareSchema(declaredInput)
			: Maps.of(Fields.TYPE, Fields.OBJECT);
		AMap<AString, ACell> entry = Maps.of(
			Fields.NAME, toolName,
			Fields.TITLE, RT.getIn(meta, Fields.NAME),
			Fields.DESCRIPTION, RT.getIn(meta, Fields.DESCRIPTION),
			Fields.INPUT_SCHEMA, inputSchema
		);
		// A declared outputSchema obliges every result to carry conforming
		// structuredContent, which MCP permits only for JSON objects (spec
		// 2025-06-18) — so only genuinely object-typed declared outputs are
		// advertised; scalar and undeclared outputs make no schema claim and
		// arrive as text content.
		AMap<AString, ACell> declaredOutput = RT.ensureMap(RT.getIn(op, Fields.OUTPUT));
		if (declaredOutput != null && Fields.OBJECT.equals(declaredOutput.get(Fields.TYPE))) {
			entry = entry.assoc(Fields.OUTPUT_SCHEMA, prepareSchema(declaredOutput));
		}
		// MCP annotations are advisory client hints (read-only, destructive,
		// idempotent, open-world and title). Native and bridged operations store
		// them under mcp.annotations; expose them verbatim so clients can apply
		// confirmation UX without treating the hints as authorisation.
		AMap<AString, ACell> annotations =
			RT.ensureMap(RT.getIn(meta, Strings.intern("mcp"), Strings.intern("annotations")));
		if (annotations != null && annotations.count() > 0) {
			entry = entry.assoc(Strings.intern("annotations"), annotations);
		}
		return entry;
	}

	/**
	 * Legacy per-adapter listing used by tests. Walks an adapter's installed
	 * assets directly (bypassing the registry) and returns MCP-shaped tool
	 * entries for any with a map-form operation.
	 */
	private AMap<AString, ACell> checkTool(AMap<AString, ACell> meta) {
		AString toolName = mcpToolNameFor(meta);
		if (toolName == null) return null;
		return buildToolEntry(toolName, meta);
	}

	/** Keys to strip from schemas before exposing via MCP */
	private static final AString SECRET_KEY = Strings.intern("secret");

	/** Prepare a declared schema for MCP exposure: strip covia-internal keys
	 *  and warn on structurally invalid schemas. Never invents or rewrites
	 *  fields — what the op declares is what clients see; conformance of the
	 *  declarations is test-enforced, not silently patched. */
	private AMap<AString, ACell> prepareSchema(AMap<AString, ACell> schema) {
		schema = stripKeys(schema);
		String err = JsonSchema.checkSchema(schema);
		if (err != null) {
			log.warn("Invalid MCP tool schema: {}", err);
		}
		return schema;
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> stripKeys(AMap<AString, ACell> schema) {
		schema = schema.dissoc(SECRET_KEY).dissoc(Fields.SECRET_FIELDS);
		ACell propsCell = schema.get(Fields.PROPERTIES);
		if (propsCell instanceof AMap<?,?> props) {
			AMap<AString, ACell> cleanProps = (AMap<AString, ACell>) props;
			long n = props.count();
			for (long i = 0; i < n; i++) {
				var entry = (MapEntry<AString, ACell>) props.entryAt(i);
				if (entry.getValue() instanceof AMap<?,?> propSchema) {
					AMap<AString, ACell> cleaned = stripKeys((AMap<AString, ACell>) propSchema);
					if (cleaned != propSchema) cleanProps = cleanProps.assoc(entry.getKey(), cleaned);
				}
			}
			if (cleanProps != props) schema = schema.assoc(Fields.PROPERTIES, cleanProps);
		}
		ACell itemsCell = schema.get(Fields.ITEMS);
		if (itemsCell instanceof AMap<?,?> itemsMap) {
			AMap<AString, ACell> cleaned = stripKeys((AMap<AString, ACell>) itemsMap);
			if (cleaned != itemsMap) schema = schema.assoc(Fields.ITEMS, cleaned);
		}
		return schema;
	}
}
