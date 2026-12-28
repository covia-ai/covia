package covia.adapter.kubernetes;

import static covia.adapter.kubernetes.KubeObject.list;
import static covia.adapter.kubernetes.KubeObject.str;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.exception.ConfigurationException;
import covia.exception.ConflictException;
import covia.exception.ForbiddenException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.venue.Engine;
import covia.venue.RequestContext;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.Pair;
import io.kubernetes.client.util.ClientBuilder;
import io.kubernetes.client.util.KubeConfig;
import okhttp3.Call;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okio.BufferedSource;

/**
 * The live connection to one cluster: the official client's authentication
 * (kubeconfig credentials, exec plugins and token refresh, or the pod's
 * service account), raw JSON requests against the Kubernetes REST API, and
 * the cluster's discovered kinds.
 *
 * <p>Every request is checked against the calling operation's outbound HTTP
 * authority as it is sent ({@link Engine#requireOutboundHttp}), with the
 * cluster's API server as the operator-configured endpoint. Redirects are not
 * followed. The connection is built on first use, so a cluster that cannot be
 * reached or authenticated to fails its calls, not the venue's start.</p>
 */
final class KubeClient implements AutoCloseable {

	/** The field manager {@code kubernetes:apply} is recorded under. */
	static final String FIELD_MANAGER = "covia";
	/**
	 * The field manager {@code kubernetes:secret} is recorded under: apart from
	 * {@code apply}'s, so applying a manifest of the same Secret that leaves out
	 * a key the secret operation set does not remove it.
	 */
	static final String SECRET_FIELD_MANAGER = "covia-secret";
	/**
	 * The field managers {@code kubernetes:scale} and {@code kubernetes:restart}
	 * are recorded under: their changes are updates, not applies, so a replica
	 * count or restart stamp never becomes part of what {@code apply} owns.
	 */
	static final String SCALE_FIELD_MANAGER = "covia-scale";
	static final String RESTART_FIELD_MANAGER = "covia-restart";
	static final String JSON_TYPE = "application/json";
	static final String APPLY_TYPE = "application/apply-patch+yaml";
	static final String MERGE_PATCH_TYPE = "application/merge-patch+json";
	/** Ask for the table kubectl prints, falling back to a plain list where a server cannot. */
	static final String TABLE_TYPE = "application/json;as=Table;v=v1;g=meta.k8s.io,application/json";
	/**
	 * Any type, for a pod's log: the API server streams it as plain text but
	 * refuses {@code Accept: text/plain} (406), as it negotiates against its
	 * JSON, YAML and protobuf encoders.
	 */
	static final String ANY_TYPE = "*/*";
	private static final String[] AUTH = { "BearerToken" };
	private static final Duration TOKEN_REFRESH = Duration.ofMinutes(10);
	static final int CONNECT_TIMEOUT_MILLIS = 10_000;
	static final int READ_TIMEOUT_MILLIS = 60_000;
	/**
	 * The longest one watch runs before the server ends it, below the read
	 * timeout, so a watch on which nothing happens ends at the server rather
	 * than failing at the client; a longer wait watches again.
	 */
	static final int WATCH_ROUND_SECONDS = 50;
	/** How long discovered kinds are trusted before an unknown kind triggers a fresh discovery. */
	static final long CATALOG_FRESH_MILLIS = 30_000;
	static final long CATALOG_MAX_AGE_MILLIS = 300_000;
	/** Objects asked for in one page of a list read whole. */
	static final int PAGE = 500;
	/** Longest message from the cluster quoted in a failure. */
	static final int MAX_QUOTED = 1500;

	public static final String SETUP_FAILED = "Could not set up the connection to cluster '%s': %s";
	public static final String UNREACHABLE = "Could not reach cluster '%s' at %s: %s";
	public static final String SAYS = " Kubernetes says: %s";
	public static final String BAD_REQUEST = "Cluster '%s' refused to %s as a bad request.";
	public static final String CREDENTIALS_REFUSED = "Cluster '%s' refused the venue's credentials (HTTP 401); the venue operator must fix adapters.kubernetes.clusters.%s.";
	public static final String FORBIDDEN = "Cluster '%s' does not let the venue's Kubernetes account %s (its RBAC refused it).";
	public static final String NOT_FOUND = "Cluster '%s' has no %s.";
	public static final String NOT_ALLOWED = "Cluster '%s' does not allow you to %s.";
	public static final String CONFLICT = "Cluster '%s' refused to %s because of a conflict.";
	public static final String APPLY_CONFLICT_HINT = " Other field managers own some of these fields; pass force: true to take them over.";
	public static final String SECRET_CONFLICT_HINT = " The Secret changed, or was created, while it was being written; call again to work from what is there now.";
	public static final String INVALID = "Cluster '%s' rejected %s as invalid.";
	public static final String FAILED = "Cluster '%s' failed to %s (HTTP %d).";
	public static final String NOT_JSON = "Cluster '%s' answered %s with something other than JSON";
	public static final String NO_CALLER = "Kubernetes request sent outside an operation";
	public static final String PATH_CHANGED = "Refused to %s: the names given would send the request to another path";

	private static final ThreadLocal<RequestContext> CALLER = new ThreadLocal<>();

	final ClusterSpec spec;
	/** The venue, looked up at each send: an adapter is configured before it is installed. */
	private final Supplier<Engine> engine;
	/** Guarded by {@code this}. */
	private ApiClient api;
	private volatile String server;
	private volatile ResourceCatalog catalog;
	private volatile long catalogLoadedAt;

	KubeClient(ClusterSpec spec, Supplier<Engine> engine) {
		this.spec = spec;
		this.engine = engine;
	}

	/** One answer: its HTTP status and body. */
	record Answer(int status, byte[] body) {
		String text() {
			return body == null ? "" : new String(body, StandardCharsets.UTF_8);
		}
	}

	/** The API server's origin, once connected; else what the spec names. */
	String serverOrigin() {
		String s = server;
		if (s != null) return AAdapter.origin(s);
		return spec.inCluster() ? "the in-cluster API server" : "the server in " + spec.kubeconfig();
	}

	private synchronized ApiClient api() {
		if (api != null) return api;
		ApiClient client;
		try {
			if (spec.inCluster()) {
				client = ClientBuilder.cluster().build();
			} else {
				KubeConfig config = ClusterSpec.load(spec.kubeconfig(), "adapters.kubernetes.clusters." + spec.name());
				if (spec.context() != null) config.setContext(spec.context());
				client = ClientBuilder.kubeconfig(config, TOKEN_REFRESH).build();
			}
		} catch (IOException | RuntimeException e) {
			if (e instanceof ConfigurationException ce) throw ce;
			throw new ConfigurationException(SETUP_FAILED.formatted(spec.name(), Text.rootMessage(e)), e);
		}
		client.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
		client.setReadTimeout(READ_TIMEOUT_MILLIS);
		String base = client.getBasePath();
		OkHttpClient http = client.getHttpClient().newBuilder()
			.followRedirects(false)
			.followSslRedirects(false)
			.addInterceptor(chain -> authorise(chain, base))
			.build();
		client.setHttpClient(http);
		this.server = base;
		this.api = client;
		return client;
	}

	/** Checks each actual send against the calling operation's outbound authority. */
	private Response authorise(Interceptor.Chain chain, String base) throws IOException {
		Request request = chain.request();
		RequestContext ctx = CALLER.get();
		if (ctx == null) throw new IllegalStateException(NO_CALLER);
		engine.get().requireOutboundHttp(ctx, request.method(), request.url().toString(), base);
		return chain.proceed(request);
	}

	/**
	 * Sends one request to the API server as {@code ctx}.
	 *
	 * @param action What the request does, for failures ("get Deployment \"web\" …")
	 * @throws covia.exception.CoviaException typed by what the cluster answered
	 */
	Answer send(RequestContext ctx, String method, String path, List<Pair> query, byte[] body,
			String contentType, String accept, String action) {
		return send(ctx, method, path, query, body, contentType, accept, action, null);
	}

	/**
	 * As above, with what a conflict (HTTP 409) should tell the caller to do,
	 * which depends on the operation that sent the request.
	 */
	Answer send(RequestContext ctx, String method, String path, List<Pair> query, byte[] body,
			String contentType, String accept, String action, String conflictHint) {
		Call call = call(method, path, query, body, contentType, accept, action);
		CALLER.set(ctx);
		try (Response response = call.execute()) {
			byte[] bytes = response.body().bytes();
			if (!response.isSuccessful()) {
				throw failure(response.code(), new String(bytes, StandardCharsets.UTF_8), action, conflictHint);
			}
			return new Answer(response.code(), bytes);
		} catch (IOException e) {
			throw new UnavailableException(UNREACHABLE.formatted(spec.name(), serverOrigin(), Text.rootMessage(e)), e);
		} finally {
			CALLER.remove();
		}
	}

	/**
	 * Watches the collection at {@code path}, narrowed by {@code query}, which
	 * carries {@code watch=true} and the {@code timeoutSeconds} after which the
	 * server ends the watch. Each event ({@code {type, object}}) goes to
	 * {@code event} until it returns true or the server ends the watch. When
	 * {@code ended} completes first, the watch is cut off and fails as an
	 * unreachable server does.
	 *
	 * @return Whether {@code event} ended the watch
	 */
	boolean watch(RequestContext ctx, String path, List<Pair> query, String action,
			CompletableFuture<?> ended, Predicate<ACell> event) {
		Call call = call("GET", path, query, null, null, JSON_TYPE, action);
		ended.whenComplete((result, error) -> call.cancel());
		CALLER.set(ctx);
		try (Response response = call.execute()) {
			if (!response.isSuccessful()) {
				throw failure(response.code(), response.body().string(), action, null);
			}
			BufferedSource source = response.body().source();
			String line;
			while ((line = source.readUtf8Line()) != null) {
				if (line.isBlank()) continue;
				ACell parsed;
				try {
					parsed = JSON.parse(line);
				} catch (RuntimeException e) {
					throw new ResponseException(NOT_JSON.formatted(spec.name(), action), e);
				}
				if (event.test(parsed)) return true;
			}
			return false;
		} catch (IOException e) {
			throw new UnavailableException(UNREACHABLE.formatted(spec.name(), serverOrigin(), Text.rootMessage(e)), e);
		} finally {
			CALLER.remove();
		}
	}

	/** One request, built by the client so it carries its authentication, refused if its URL would reach another path. */
	private Call call(String method, String path, List<Pair> query, byte[] body, String contentType, String accept, String action) {
		ApiClient client = api();
		Map<String, String> headers = new HashMap<>();
		if (accept != null) headers.put("Accept", accept);
		if (contentType != null) headers.put("Content-Type", contentType);
		Call call;
		try {
			call = client.buildCall(client.getBasePath(), path, method, query == null ? List.of() : query,
				List.of(), body, headers, Map.of(), Map.of(), AUTH, null);
		} catch (ApiException e) {
			throw new IllegalStateException("Kubernetes request could not be built: " + method + " " + path, e);
		}
		// Authority was checked for this path: refuse a request whose URL would reach another one
		String expected = basePath(client) + path;
		if (!call.request().url().encodedPath().equals(expected)) {
			throw new InvalidInputException(PATH_CHANGED.formatted(action));
		}
		return call;
	}

	/** The full URL of {@code path} on the API server, for checks that need the destination. */
	String url(String path) {
		String base = api().getBasePath();
		return (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + path;
	}

	/** The path part of the API server's URL, without a trailing slash: empty unless it sits behind a proxy path. */
	private static String basePath(ApiClient client) {
		String raw = java.net.URI.create(client.getBasePath()).getRawPath();
		if (raw == null) return "";
		return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
	}

	/** A GET whose answer is JSON. */
	ACell getJson(RequestContext ctx, String path, List<Pair> query, String accept, String action) {
		return json(send(ctx, "GET", path, query, null, null, accept == null ? JSON_TYPE : accept, action), action);
	}

	/** The objects of {@code type} in {@code namespace}, or everywhere when null, page by page, up to {@code max} of them. */
	List<AMap<AString, ACell>> listAll(RequestContext ctx, ResourceType type, String namespace, String fieldSelector,
			String accept, int max) {
		List<AMap<AString, ACell>> items = new ArrayList<>();
		String next = null;
		do {
			ACell page = getJson(ctx, type.collectionPath(namespace), query("fieldSelector", fieldSelector,
				"limit", Integer.toString(PAGE), "continue", next), accept, "list " + type.allIn(namespace));
			for (ACell cell : list(page, "items")) {
				AMap<AString, ACell> item = RT.castMap(cell);
				if (item != null && items.size() < max) items.add(item);
			}
			next = str(page, "metadata", "continue");
		} while (next != null && items.size() < max);
		return items;
	}

	ACell json(Answer answer, String action) {
		try {
			return JSON.parse(answer.text());
		} catch (RuntimeException e) {
			throw new ResponseException(NOT_JSON.formatted(spec.name(), action), e);
		}
	}

	/** The failure for what the cluster answered, typed by its status, with the cluster's own message. */
	RuntimeException failure(int code, String body, String action, String conflictHint) {
		String says = says(body);
		String name = spec.name();
		String object = action.replaceFirst("^\\w+ ", "");
		return switch (code) {
			case 400 -> new InvalidInputException(BAD_REQUEST.formatted(name, action) + says);
			case 401 -> new ConfigurationException(CREDENTIALS_REFUSED.formatted(name, name) + says);
			case 403 -> new ForbiddenException(FORBIDDEN.formatted(name, action) + says);
			case 404 -> new NotFoundException(NOT_FOUND.formatted(name, object) + says, object);
			case 405 -> new UnsupportedException(NOT_ALLOWED.formatted(name, action) + says);
			case 409 -> new ConflictException(CONFLICT.formatted(name, action) + withHint(says, conflictHint));
			case 422 -> new InvalidInputException(INVALID.formatted(name, object) + says);
			case 429, 500, 502, 503, 504 -> new UnavailableException(FAILED.formatted(name, action, code) + says);
			default -> new ResponseException(FAILED.formatted(name, action, code) + says);
		};
	}

	/** What the cluster said, then the hint as a sentence of its own, when there is one. */
	private static String withHint(String says, String hint) {
		if (hint == null) return says;
		boolean ended = says.isEmpty() || says.endsWith(".") || says.endsWith("…") || says.endsWith("?") || says.endsWith("!");
		return says + (ended ? "" : ".") + hint;
	}

	/** {@code " Kubernetes says: …"} from a Status body, or empty when it has no message. */
	static String says(String body) {
		if (body == null || body.isBlank()) return "";
		String message;
		try {
			ACell status = JSON.parse(body);
			message = str(status, "message");
			if (message == null) {
				List<String> parts = new ArrayList<>();
				for (ACell cause : list(status, "details", "causes")) {
					String field = str(cause, "field");
					String m = str(cause, "message");
					if (m != null) parts.add(field == null ? m : field + ": " + m);
				}
				message = String.join("; ", parts);
			}
		} catch (RuntimeException notJson) {
			message = body.strip();
		}
		if (message.isBlank()) return "";
		if (message.length() > MAX_QUOTED) message = message.substring(0, MAX_QUOTED) + "…";
		return SAYS.formatted(message);
	}

	// ------------------------------------------------------------ discovery

	/** The kinds the cluster serves, discovered once and refreshed when stale. */
	ResourceCatalog catalog(RequestContext ctx, boolean refresh) {
		ResourceCatalog c = catalog;
		long age = System.currentTimeMillis() - catalogLoadedAt;
		if (!refresh && c != null && age < CATALOG_MAX_AGE_MILLIS) return c;
		String action = "list the kinds it serves";
		record Group(String name, String version) {}
		List<Group> groups = new ArrayList<>();
		groups.add(new Group("", "v1"));
		for (ACell g : list(getJson(ctx, "/apis", null, null, action), "groups")) {
			String version = str(g, "preferredVersion", "version");
			for (ACell v : list(g, "versions")) if (version == null) version = str(v, "version");
			if (str(g, "name") != null && version != null) groups.add(new Group(str(g, "name"), version));
		}
		List<Supplier<ACell>> reads = new ArrayList<>();
		for (Group g : groups) reads.add(() -> kindsIn(ctx, g.name(), g.version(), action));
		List<ACell> found = Reads.all(reads);
		List<ResourceType> types = new ArrayList<>();
		for (int i = 0; i < groups.size(); i++) {
			ResourceCatalog.addDiscovered(types, groups.get(i).name(), groups.get(i).version(), found.get(i));
		}
		c = new ResourceCatalog(types);
		catalog = c;
		catalogLoadedAt = System.currentTimeMillis();
		return c;
	}

	/** One group's discovery document; null for an aggregated API whose backing service is down, so its kinds are left out. */
	private ACell kindsIn(RequestContext ctx, String group, String version, String action) {
		if (group.isEmpty()) return getJson(ctx, "/api/" + version, null, null, action);
		try {
			return getJson(ctx, "/apis/" + group + "/" + version, null, null, action);
		} catch (UnavailableException | ResponseException | NotFoundException e) {
			// A cluster that cannot be reached at all fails the discovery
			if (e.getCause() instanceof IOException) throw e;
			return null;
		}
	}

	/** The kind {@code kind} names, rediscovering once when it is unknown and the catalog is not fresh. */
	ResourceType resolve(RequestContext ctx, String kind, String apiVersion) {
		ResourceCatalog c = catalog(ctx, false);
		ResourceType t = c.find(kind, apiVersion);
		if (t == null && System.currentTimeMillis() - catalogLoadedAt > CATALOG_FRESH_MILLIS) {
			c = catalog(ctx, true);
			t = c.find(kind, apiVersion);
		}
		if (t == null) throw c.unknown(spec.name(), kind, apiVersion);
		return t;
	}

	/** Has the next call discover the cluster's kinds afresh, after a change to what it serves. */
	void forgetCatalog() {
		catalog = null;
	}

	/** The server's version, such as {@code v1.35.2}. */
	String version(RequestContext ctx) {
		return str(getJson(ctx, "/version", null, null, "report its version"), "gitVersion");
	}

	static List<Pair> query(String... nameValues) {
		List<Pair> out = new ArrayList<>();
		for (int i = 0; i + 1 < nameValues.length; i += 2) {
			if (nameValues[i + 1] != null) out.add(new Pair(nameValues[i], nameValues[i + 1]));
		}
		return out;
	}

	@Override
	public synchronized void close() {
		if (api == null) return;
		OkHttpClient http = api.getHttpClient();
		http.dispatcher().executorService().shutdown();
		http.connectionPool().evictAll();
		api = null;
	}
}
