package covia.adapter;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.MapEntry;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.AuthException;
import covia.exception.CapabilityDeniedException;
import covia.exception.InvalidInputException;
import covia.exception.ResponseException;
import covia.grid.client.HttpClients;
import covia.utils.HTTPURLs;
import covia.venue.Credentials;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Outbound HTTP for agents and workflows, SSRF-guarded.
 *
 * <p><b>SSRF guard.</b> Every URL — the first request and every redirect hop,
 * and the URLs other outbound adapters submit through {@link #requireSafeUrl}
 * — must be http(s), must resolve, and must not resolve to an address
 * {@link GuardedResolver#isBlocked} refuses unless its host is on the allow
 * list. The block list is checked first and always wins. Both lists come from
 * the operator ({@code adapters.http.allowedHosts} / {@code blockedHosts}) or
 * from an embedding host ({@link #addAllowedHost}, {@link #addBlockedHost}).
 * A name that passes is held by {@link GuardedResolver}, the JVM's resolver,
 * so every later lookup of it, including the one a client makes when it
 * connects, is held to the same rule. A caller who may have the venue dial
 * anywhere ({@link Engine#outboundUnrestricted}) has its own requests and
 * their redirect hops sent unchecked.</p>
 *
 * <p><b>User-Agent (#422).</b> A caller who supplies no {@code User-Agent}
 * gets the venue's — {@code Covia/<version> (+https://covia.ai)} unless the
 * operator sets {@code adapters.http.userAgent} — because public APIs refuse
 * anonymous clients. An explicit caller value always wins, whatever its case.</p>
 *
 * <p><b>Redirects (#423).</b> The client never follows redirects itself; the
 * adapter does, so that every hop passes the guard. A chain is bounded by
 * {@code adapters.http.maxRedirects} (default {@value #DEFAULT_MAX_REDIRECTS})
 * and refused on a loop; 303 re-requests with GET, 301/302 do so for POST, and
 * 307/308 keep the method and body. Credentials — {@code Authorization},
 * {@code Cookie}, every {@code secretHeaders} value and the bearer — are
 * dropped on a change of origin (scheme, host or port). Retained secret and
 * OAuth headers are authorised again for each destination. URL-secret grants
 * constrain every hop, even if a redirect removes the value from the URL.
 * The result names the final {@code url} and lists the {@code redirects}
 * taken; {@code followRedirects: false} returns the redirect response itself.</p>
 *
 * <p><b>Size.</b> A response body over {@code adapters.http.maxResponseBytes}
 * fails the request.</p>
 */
public class HTTPAdapter extends AAdapter {

	public static final Logger log = LoggerFactory.getLogger(HTTPAdapter.class);

	// Operator configuration keys (adapters.http.*)
	static final AString K_USER_AGENT = Strings.intern("userAgent");
	static final AString K_ALLOWED_HOSTS = Strings.intern("allowedHosts");
	static final AString K_BLOCKED_HOSTS = Strings.intern("blockedHosts");
	static final AString K_MAX_REDIRECTS = Strings.intern("maxRedirects");
	static final AString K_MAX_RESPONSE_BYTES = Strings.intern("maxResponseBytes");

	/** Redirect hops followed when the operator sets no limit. */
	public static final int DEFAULT_MAX_REDIRECTS = 5;
	/** The most hops an operator may allow. */
	public static final int MAX_REDIRECTS_CEILING = 20;
	/** The longest response body taken when the operator sets no limit: 32 MiB. */
	public static final long DEFAULT_MAX_RESPONSE_BYTES = 32L * 1024 * 1024;
	/** The longest response body an operator may allow, which has to fit in one string: 1 GiB. */
	public static final long MAX_RESPONSE_BYTES_CEILING = 1024L * 1024 * 1024;

	/** A setting out of its range; takes its key and the ends of the range. */
	public static final String NOT_IN_RANGE = "adapters.http.%s must be an integer from %d to %d";
	/** A response longer than {@code maxResponseBytes}, which it takes. */
	public static final String RESPONSE_TOO_LARGE =
		"The response is larger than the %d bytes this venue accepts (adapters.http.maxResponseBytes)";

	private static final String USER_AGENT_HEADER = "User-Agent";
	private static final String CONTENT_TYPE_HEADER = "Content-Type";
	private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH");

	// One HttpClient shared by every venue in the process: each client holds a
	// selector thread for its lifetime, so one per adapter accumulates them.
	// Redirects are followed by the adapter, never by the client, so every hop
	// is guarded.
	private static final HttpClient httpClient = HttpClients.newBuilder()
		.connectTimeout(Duration.ofSeconds(10))
		.followRedirects(HttpClient.Redirect.NEVER)
		.build();

	/** Hosts an embedding host allowed programmatically (bypass SSRF checks). */
	private final Set<String> allowList = new HashSet<>();

	/** Hosts an embedding host blocked programmatically (checked before allowList). */
	private final Set<String> blockList = new HashSet<>();

	/** Operator lists from {@code adapters.http}, replaced on every {@link #configure}. */
	private volatile Set<String> configuredAllow = Set.of();
	private volatile Set<String> configuredBlock = Set.of();

	private volatile String userAgent = defaultUserAgent();
	private volatile int maxRedirects = DEFAULT_MAX_REDIRECTS;
	private volatile long maxResponseBytes = DEFAULT_MAX_RESPONSE_BYTES;

	/** The User-Agent sent when a caller supplies none: the venue's own. */
	public static String defaultUserAgent() {
		return "Covia/" + Engine.jarVersion() + " (+https://covia.ai)";
	}

	// ========== Configuration ==========

	@Override
	public void configure(AMap<AString, ACell> config, boolean strict) {
		String agent = defaultUserAgent();
		Set<String> allow = Set.of();
		Set<String> block = Set.of();
		int hops = DEFAULT_MAX_REDIRECTS;
		long bytes = DEFAULT_MAX_RESPONSE_BYTES;
		if (config != null) {
			ACell ua = config.get(K_USER_AGENT);
			if (ua != null) {
				AString s = RT.ensureString(ua);
				if (s == null || s.toString().isBlank()) {
					throw new ConfigurationException("adapters.http.userAgent must be a non-empty string");
				}
				agent = s.toString();
			}
			allow = hosts(config.get(K_ALLOWED_HOSTS), K_ALLOWED_HOSTS);
			block = hosts(config.get(K_BLOCKED_HOSTS), K_BLOCKED_HOSTS);
			hops = (int) number(config, K_MAX_REDIRECTS, hops, 0, MAX_REDIRECTS_CEILING);
			bytes = number(config, K_MAX_RESPONSE_BYTES, bytes, 1, MAX_RESPONSE_BYTES_CEILING);
		}
		userAgent = agent;
		configuredAllow = allow;
		allow.forEach(GuardedResolver::release);
		configuredBlock = block;
		maxRedirects = hops;
		maxResponseBytes = bytes;
	}

	/** The integer setting {@code key}, or {@code fallback} when it isn't given. */
	private static long number(AMap<AString, ACell> config, AString key, long fallback, long min, long max) {
		ACell value = config.get(key);
		if (value == null) return fallback;
		CVMLong n = RT.ensureLong(value);
		if (n == null || n.longValue() < min || n.longValue() > max) {
			throw new ConfigurationException(NOT_IN_RANGE.formatted(key, min, max));
		}
		return n.longValue();
	}

	private static Set<String> hosts(ACell raw, AString key) {
		if (raw == null) return Set.of();
		AVector<ACell> values = RT.ensureVector(raw);
		if (values == null) {
			throw new ConfigurationException("adapters.http." + key + " must be an array of host names");
		}
		Set<String> out = new HashSet<>();
		for (long i = 0; i < values.count(); i++) {
			AString host = RT.ensureString(values.get(i));
			if (host == null || !host.toString().matches("\\S+")) {
				throw new ConfigurationException("adapters.http." + key
					+ "[" + i + "] must be a host name");
			}
			out.add(GuardedResolver.hostKey(host.toString()));
		}
		return Set.copyOf(out);
	}

	/** Published at {@code v/info/adapters/http}: the effective settings a caller may rely on. */
	@Override
	public AMap<AString, ACell> info() {
		return Maps.of(
			K_USER_AGENT, Strings.create(userAgent),
			K_MAX_REDIRECTS, CVMLong.create(maxRedirects),
			K_MAX_RESPONSE_BYTES, CVMLong.create(maxResponseBytes),
			K_ALLOWED_HOSTS, sorted(configuredAllow),
			K_BLOCKED_HOSTS, sorted(configuredBlock));
	}

	private static AVector<ACell> sorted(Set<String> values) {
		AVector<ACell> out = Vectors.empty();
		for (String s : new TreeSet<>(values)) out = out.conj(Strings.create(s));
		return out;
	}

	/** The User-Agent sent when a caller supplies none. */
	public String getUserAgent() {
		return userAgent;
	}

	/** The longest redirect chain followed; 0 returns redirect responses unfollowed. */
	public int getMaxRedirects() {
		return maxRedirects;
	}

	/**
	 * Add a host pattern to the allow list (bypasses SSRF checks).
	 * @param host Hostname to allow (e.g. "internal-api.company.com")
	 */
	public void addAllowedHost(String host) {
		allowList.add(GuardedResolver.hostKey(host));
		GuardedResolver.release(host);
	}

	/**
	 * Add a host pattern to the block list (checked before allow list).
	 * @param host Hostname to block
	 */
	public void addBlockedHost(String host) {
		blockList.add(GuardedResolver.hostKey(host));
	}

	// ========== SSRF guard ==========

	/**
	 * Public SSRF guard for other outbound-connecting adapters (MCP server
	 * bridging, #80): the same validation and the same operator allow/block
	 * lists as this adapter's own requests — binding a remote server can
	 * never reach anything a direct HTTP call couldn't.
	 *
	 * @param url URL string to validate
	 * @throws InvalidInputException if malformed, blocked or private
	 */
	public void requireSafeUrl(String url) {
		URI uri = HTTPURLs.normalize(url);
		validateURL(uri, false);
	}

	/** Opening of the refusal for a host that resolves to a private or internal address. */
	public static final String PRIVATE_ADDRESS = GuardedResolver.PRIVATE_ADDRESS;

	/** A header the client refuses; takes its name. */
	public static final String HEADER_NOT_SENDABLE = "Header %s cannot be sent: its name is reserved or malformed, or its value holds a line break or another character no header can";

	/** Opening of the refusal for a host on a block list. */
	public static final String BLOCKED_HOST = "Host is blocked: ";

	/** Why the guard passes no host off its allow list: the JVM resolves names without {@link GuardedResolver}. */
	public static final String RESOLVER_INACTIVE = "SSRF validation unavailable: the JVM's name resolver is not "
		+ GuardedResolver.class.getName() + " (is jdk.net.hosts.file set, or another InetAddressResolverProvider first on the class path?)";

	@Override
	public void start() {
		if (!GuardedResolver.isActive()) log.error(RESOLVER_INACTIVE);
	}

	/**
	 * The host half of the guard, for outbound targets that are not URLs (a
	 * Convex peer): the block list always wins, the allow list bypasses the
	 * address check, and otherwise the host must resolve and none of its
	 * addresses may be one {@link GuardedResolver#isBlocked} refuses. A host
	 * that passes is held to that rule for every later lookup.
	 *
	 * @param host Host name or address literal
	 * @throws InvalidInputException if the host is blocked, private or unresolvable
	 * @throws ConfigurationException if the JVM does not resolve through {@link GuardedResolver}
	 */
	public void requireSafeHost(String host) {
		if (host == null || host.isEmpty()) {
			throw new InvalidInputException("No host to check");
		}
		String key = GuardedResolver.hostKey(host);

		// Block list always wins
		if (blockList.contains(key) || configuredBlock.contains(key)) {
			throw new InvalidInputException(BLOCKED_HOST + host);
		}

		// Allow list bypasses SSRF checks
		if (allowList.contains(key) || configuredAllow.contains(key)) {
			return;
		}

		if (!GuardedResolver.isActive()) {
			throw new ConfigurationException(RESOLVER_INACTIVE);
		}
		requirePublic(host);
		// Held from here on. Checking again covers an answer that changed
		// before the hold took effect; any later answer is the resolver's to check.
		GuardedResolver.hold(host);
		requirePublic(host);
	}

	/** The host resolves, and to no address the rule blocks. */
	private static void requirePublic(String host) {
		try {
			for (InetAddress addr : InetAddress.getAllByName(host)) {
				if (GuardedResolver.isBlocked(addr)) {
					throw new InvalidInputException(
						PRIVATE_ADDRESS + host
						+ " (resolved to " + addr.getHostAddress() + ")"
						+ ". Add it to adapters.http.allowedHosts if this is intentional.");
				}
			}
		} catch (UnknownHostException e) {
			throw new InvalidInputException("Cannot resolve host: " + host);
		}
	}

	/**
	 * Validates a URL for SSRF safety: it has a host, its scheme is http(s),
	 * and, unless the caller may have the venue dial anywhere, its host passes
	 * {@link #requireSafeHost}.
	 *
	 * @param uri URI to validate
	 * @param unrestricted Whether the caller may have the venue dial anywhere
	 * @throws InvalidInputException if the URL targets a blocked or private address
	 */
	private void validateURL(URI uri, boolean unrestricted) {
		String host = uri.getHost();
		if (host == null) {
			throw new InvalidInputException("URL has no host: " + uri);
		}

		// Block non-HTTP(S) schemes
		String scheme = uri.getScheme();
		if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
			throw new InvalidInputException("Only HTTP/HTTPS schemes are allowed, got: " + scheme);
		}

		if (!unrestricted) requireSafeHost(host);
	}

	/** Whether the caller may have the venue dial anywhere; false with no engine to ask. */
	private boolean outboundUnrestricted(RequestContext ctx) {
		return engine != null && engine.outboundUnrestricted(ctx);
	}

	@Override
	public String getName() {
		return "http";
	}

	@Override
	public String getDescription() {
		return "HTTP client enables seamless web API integration and external service communication. " +
			   "Supports GET, POST, and other HTTP methods with custom headers, query parameters, and request bodies. " +
			   "Perfect for integrating with REST APIs, web services, and external data sources like Google Search and AI model APIs.";
	}

	@Override
	protected void installAssets() {
		// The adapter's own skill: v/skills/http lives and dies with this adapter.
		installSkill("ops-tools/http", "/skills/http.json");
		String BASE = "/asset-examples/";

		// HTTP primitives — registered in /v/ops/.
		installAsset("http/get",  BASE + "httpget.json");
		installAsset("http/post", BASE + "httppost.json");

		// Demos and orchestrations — stored in CAS only, not in the catalog.
		installExampleAsset(BASE + "http-query-example.json");
		installExampleAsset(BASE + "googlesearch.json");
		installExampleAsset(BASE + "google-search-orch.json");
		installExampleAsset(BASE + "google-search-advanced-orch.json");
		installExampleAsset(BASE + "google-search-practical-orch.json");

		log.debug("HTTP adapter assets installed successfully");
	}

	// ========== Requests ==========

	/**
	 * One outbound request as issued — and re-issued across redirects: the
	 * method, the body, the headers in order, and which header names carry
	 * credentials. {@link #follow} derives the next hop's request.
	 */
	private record Outbound(String method, String body, LinkedHashMap<String, String> headers,
			Set<String> credentials, Map<String, CredentialSource> sources) {

		HttpRequest build(URI uri) {
			HttpRequest.Builder b = HttpRequest.newBuilder().uri(uri).timeout(Duration.ofSeconds(30));
			switch (method) {
				case "GET" -> b.GET();
				case "DELETE" -> b.DELETE();
				case "POST" -> b.POST(HttpRequest.BodyPublishers.ofString(body));
				case "PUT" -> b.PUT(HttpRequest.BodyPublishers.ofString(body));
				case "PATCH" -> b.method("PATCH", HttpRequest.BodyPublishers.ofString(body));
				default -> throw new IllegalArgumentException("Unsupported HTTP method: " + method);
			}
			for (Map.Entry<String, String> h : headers.entrySet()) {
				try {
					b.header(h.getKey(), h.getValue());
				} catch (IllegalArgumentException e) {
					// Its message holds the value, which may be a credential, so it isn't passed on
					throw new InvalidInputException(HEADER_NOT_SENDABLE.formatted(h.getKey()));
				}
			}
			return b.build();
		}

		/**
		 * The request for the next hop. 303 re-requests with GET and no body;
		 * 301 and 302 do the same for a POST, as browsers do; 307 and 308 keep
		 * the method and body. Credential headers survive only within one
		 * origin.
		 */
		Outbound follow(int status, boolean sameOrigin) {
			String nextMethod = method;
			String nextBody = body;
			if (status == 303 || ((status == 301 || status == 302) && "POST".equals(method))) {
				nextMethod = "GET";
				nextBody = "";
			}
			boolean bodyDropped = !nextMethod.equals(method);
			LinkedHashMap<String, String> next = new LinkedHashMap<>();
			for (Map.Entry<String, String> h : headers.entrySet()) {
				String name = h.getKey().toLowerCase(Locale.ROOT);
				if (!sameOrigin && credentials.contains(name)) continue;
				if (bodyDropped && (name.equals("content-type") || name.equals("content-length"))) continue;
				next.put(h.getKey(), h.getValue());
			}
			Map<String, CredentialSource> retained = new LinkedHashMap<>();
			for (var entry : sources.entrySet()) {
				if (hasHeader(next, entry.getKey())) retained.put(entry.getKey(), entry.getValue());
			}
			return new Outbound(nextMethod, nextBody, next, credentials, Map.copyOf(retained));
		}
	}

	/** Authority to obtain a header value, retained only while that header travels. */
	private record CredentialSource(String reference, boolean bearer) { }

	private String credentialValue(CredentialSource source, RequestContext ctx, String destination) {
		String ref = source.reference();
		return source.bearer() ? OutboundCredentials.bearer(engine, ctx, ref, destination)
			: OutboundCredentials.header(engine, ctx, ref, "secretHeaders", destination);
	}

	/** Re-authorise retained headers; URL-secret grants constrain the whole chain. */
	private Outbound authorizeRedirect(Outbound request, URI target, RequestContext ctx,
			Map<String, String> redactions) {
		String destination = target.toString();
		try {
			LinkedHashMap<String, String> headers = new LinkedHashMap<>(request.headers());
			for (var entry : request.sources().entrySet()) {
				putHeader(headers, entry.getKey(), credentialValue(entry.getValue(), ctx, destination));
			}
			for (String placeholder : new HashSet<>(redactions.values())) {
				String ref = placeholder.substring(1, placeholder.length() - 1);
				resolveSecret(Strings.create(ref), ctx, "url secret", destination);
			}
			return new Outbound(request.method(), request.body(), headers, request.credentials(), request.sources());
		} catch (AuthException e) {
			throw redactDenial(e, redactions);
		}
	}

	private static AuthException redactDenial(AuthException e, Map<String, String> redactions) {
		if (redactions.isEmpty()) return e;
		String message = redact(e.getMessage(), redactions);
		if (e instanceof CapabilityDeniedException denied) {
			return denied.withMessage(message);
		}
		return new AuthException(message);
	}

	/** Sets a header, replacing any existing one of the same name in any case. */
	private static void putHeader(LinkedHashMap<String, String> headers, String name, String value) {
		headers.keySet().removeIf(k -> k.equalsIgnoreCase(name));
		headers.put(name, value);
	}

	private static boolean hasHeader(LinkedHashMap<String, String> headers, String name) {
		for (String k : headers.keySet()) if (k.equalsIgnoreCase(name)) return true;
		return false;
	}

	public static boolean isRedirect(int status) {
		return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
	}

	/** Same scheme, host and effective port. */
	public static boolean sameOrigin(URI a, URI b) {
		return a.getScheme() != null && a.getScheme().equalsIgnoreCase(b.getScheme())
			&& a.getHost() != null && a.getHost().equalsIgnoreCase(b.getHost())
			&& port(a) == port(b);
	}

	private static int port(URI uri) {
		if (uri.getPort() != -1) return uri.getPort();
		return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String subOp = getSubOperation(meta);

		AString url=RT.ensureString(RT.getIn(input, Fields.URL));
		if (url == null) throw new InvalidInputException("url is required");
		AString methodField=RT.ensureString(RT.getIn(input, Fields.METHOD));
		if ((methodField==null)&&(subOp!=null)) {
			methodField=Strings.create(subOp);
		}

		AMap<AString, ACell> headers = optionalMap(input, Fields.HEADERS);
		AMap<AString, ACell> queryParams = optionalMap(input, Fields.QUERY_PARAMS);
		ACell bodyField=RT.getIn(input, Fields.BODY);
		AString bearerSecret = Credentials.input(input, Fields.BEARER_SECRET);
		AMap<AString, ACell> secretHeaders = optionalMap(input, Fields.SECRET_HEADERS);
		boolean follow = !CVMBool.FALSE.equals(RT.getIn(input, Fields.FOLLOW_REDIRECTS)) && maxRedirects > 0;
		Map<String, String> urlRedactions = new LinkedHashMap<>();

		try {
			String method = "GET"; // default
			if (methodField != null) {
				method = methodField.toString().toUpperCase(Locale.ROOT);
			}
			if (!METHODS.contains(method)) {
				throw new InvalidInputException("Unsupported HTTP method: " + method);
			}

			// Build URL with query parameters. Inline {s/NAME} placeholders
			// resolve to stored secrets first, so a credential that an API
			// carries in the URL itself (e.g. a Telegram bot token in the path)
			// never rides in the request input — only its s/NAME reference does,
			// and SSRF validation below still runs on the resolved URL. Every URL
			// this op reports (final url, redirect trail, error chain) is masked
			// back to its placeholder via urlRedactions so the resolved token is
			// never persisted or surfaced.
			String finalUrl = resolveUrlSecrets(url.toString(), ctx, urlRedactions);
			if (queryParams != null && !queryParams.isEmpty()) {
				StringBuilder queryString = new StringBuilder();
				boolean first = true;

				for (MapEntry<AString, ACell> me : queryParams.entryVector()) {
					if (!first) {
						queryString.append("&");
					}
					queryString.append(URLEncoder.encode(me.getKey().toString(), StandardCharsets.UTF_8))
							  .append("=")
							  .append(URLEncoder.encode(scalar(me.getValue(), Fields.QUERY_PARAMS, me.getKey()), StandardCharsets.UTF_8));
					first = false;
				}

				if (queryString.length() > 0) {
					int fragmentAt = finalUrl.indexOf('#');
					String fragment = fragmentAt < 0 ? "" : finalUrl.substring(fragmentAt);
					String requestUrl = fragmentAt < 0 ? finalUrl : finalUrl.substring(0, fragmentAt);
					finalUrl = requestUrl + (requestUrl.contains("?") ? "&" : "?") + queryString + fragment;
				}
			}

			// Validate URL for SSRF safety
			URI targetUri = HTTPURLs.normalize(new URI(finalUrl));
			finalUrl = targetUri.toString();
			boolean unrestricted = outboundUnrestricted(ctx);
			validateURL(targetUri, unrestricted);
			// Substitution can change which path is sent (for example a secret
			// containing '#'). The preliminary template check is not authority
			// for that different destination. Check every URL credential again
			// against the final URI before any request is made.
			for (String placeholder : new HashSet<>(urlRedactions.values())) {
				String ref = placeholder.substring(1, placeholder.length() - 1);
				resolveSecret(Strings.create(ref), ctx, "url secret", finalUrl);
			}

			String bodyText = (bodyField == null) ? "" : JSON.printPretty(bodyField).toString();

			// Headers, in order: the caller's, then resolved secrets over any
			// literal of the same name, then the bearer, then the venue's
			// User-Agent when the caller set none (#422).
			LinkedHashMap<String, String> outHeaders = new LinkedHashMap<>();
			// These never cross an origin change, whoever set them
			Set<String> credentials = new HashSet<>(Credentials.HEADERS);
			Map<String, CredentialSource> sources = new LinkedHashMap<>();
			if (headers != null) {
				for (MapEntry<AString, ACell> me : headers.entryVector()) {
					putHeader(outHeaders, me.getKey().toString(), scalar(me.getValue(), Fields.HEADERS, me.getKey()));
				}
			}

			// Resolved secret headers override matching literal headers. The stored
			// secret is the complete header value (e.g. "Basic ..." or an API key),
			// keeping auth-scheme formatting out of the infrastructure.
			Set<String> resolvedNames = new HashSet<>();
			if (secretHeaders != null) {
				for (MapEntry<AString, ACell> entry : secretHeaders.entryVector()) {
					AString header = RT.ensureString(entry.getKey());
					AString secret = RT.ensureString(entry.getValue());
					if (header == null || header.isEmpty() || secret == null || secret.isEmpty()) {
						throw new InvalidInputException(
							"secretHeaders must map non-empty header names to secret references");
					}
					String canonical = header.toString().toLowerCase(Locale.ROOT);
					if (!resolvedNames.add(canonical)) {
						throw new InvalidInputException(
							"secretHeaders contains the same header more than once: " + header);
					}
					CredentialSource source = new CredentialSource(secret.toString(), false);
					putHeader(outHeaders, header.toString(), credentialValue(source, ctx, finalUrl));
					sources.put(canonical, source);
					credentials.add(canonical);
				}
			}

			// Backward-compatible bearer shorthand. Refuse two secret sources for
			// Authorization rather than silently choosing one.
			if (bearerSecret != null) {
				if (resolvedNames.contains("authorization")) {
					throw new InvalidInputException(
						"Specify Authorization in either secretHeaders or bearerSecret, not both");
				}
				CredentialSource source = new CredentialSource(bearerSecret.toString(), true);
				putHeader(outHeaders, "Authorization", credentialValue(source, ctx, finalUrl));
				sources.put("authorization", source);
			}

			// The declared body is a JSON value and bodyText is its JSON encoding.
			// Make that wire contract real without requiring every skill or caller to
			// repeat the same header; an explicit content type still wins.
			if (bodyField != null && ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method))
					&& !hasHeader(outHeaders, CONTENT_TYPE_HEADER)) {
				outHeaders.put(CONTENT_TYPE_HEADER, "application/json");
			}

			if (!hasHeader(outHeaders, USER_AGENT_HEADER)) {
				outHeaders.put(USER_AGENT_HEADER, userAgent);
			}

			Outbound request = new Outbound(method, bodyText, outHeaders, Set.copyOf(credentials), Map.copyOf(sources));
			Set<URI> visited = new HashSet<>();
			visited.add(targetUri);
			return send(targetUri, request, follow, maxRedirects, Vectors.empty(), visited, urlRedactions, unrestricted, ctx);

		} catch (URISyntaxException e) {
			throw new InvalidInputException(HTTPURLs.INVALID_URL);
		} catch (AuthException e) {
			throw redactDenial(e, urlRedactions);
		}
	}

	/**
	 * Sends one hop and, on a redirect the caller asked to follow, the next —
	 * each target validated exactly as the first was (#423). Loops, chains
	 * longer than the limit and refused targets fail the job naming the chain.
	 */
	private CompletableFuture<ACell> send(URI uri, Outbound request, boolean follow, int hopsLeft,
			AVector<ACell> trail, Set<URI> visited, Map<String, String> redactions, boolean unrestricted, RequestContext ctx) {
		try {
			engine.requireOutboundHttp(ctx, request.method(), uri.toString());
		} catch (AuthException e) {
			throw redactDenial(e, redactions);
		}
		return exchange(request.build(uri))
			.thenCompose(response -> {
				int code = response.statusCode();
				String location = response.headers().firstValue("Location").orElse(null);
				if (!follow || !isRedirect(code) || location == null) {
					return CompletableFuture.completedFuture(output(response, uri, trail, redactions));
				}
				URI next;
				try {
					next = HTTPURLs.normalize(uri.resolve(location.trim()));
				} catch (IllegalArgumentException | InvalidInputException e) {
					throw new ResponseException("Redirect from " + redact(uri.toString(), redactions)
						+ " has a malformed or ambiguous Location", response);
				}
				AMap<AString, ACell> hop = Maps.of(
					Fields.STATUS, CVMLong.create(code),
					Fields.FROM, Strings.create(redact(uri.toString(), redactions)),
					Fields.TO, Strings.create(redact(next.toString(), redactions)));
				AVector<ACell> hops = trail.conj(hop);
				if (hopsLeft <= 0) {
					throw new ResponseException("Too many redirects (limit " + maxRedirects + "): " + chain(hops), response);
				}
				if (!visited.add(next)) {
					throw new ResponseException("Redirect loop: " + chain(hops), response);
				}
				try {
					validateURL(next, unrestricted);
				} catch (InvalidInputException e) {
					throw new ResponseException("Redirect refused: " + e.getMessage() + " — " + chain(hops), response);
				}
				Outbound redirected = authorizeRedirect(request.follow(code, sameOrigin(uri, next)), next, ctx, redactions);
				return send(next, redirected, true, hopsLeft - 1, hops, visited, redactions, unrestricted, ctx);
			});
	}

	/** Sends one request and reads its response, up to the operator's limit on its size. */
	private CompletableFuture<HttpResponse<String>> exchange(HttpRequest request) {
		long max = maxResponseBytes;
		return httpClient.sendAsync(request, HttpClients.limited(HttpResponse.BodyHandlers.ofString(), max))
			.exceptionallyCompose(failure -> {
				for (Throwable t = failure; t != null; t = t.getCause()) {
					if (t instanceof ResponseException) failure = new ResponseException(RESPONSE_TOO_LARGE.formatted(max));
				}
				return CompletableFuture.failedFuture(failure);
			});
	}

	/** The chain so far, for a failure message: {@code a -> b -> c}. */
	private static String chain(AVector<ACell> hops) {
		StringBuilder sb = new StringBuilder();
		for (long i = 0; i < hops.count(); i++) {
			// Bind to ACell first: a generic getIn in argument position would pick
			// append(CharSequence) and fail its cast at runtime.
			ACell from = RT.getIn(hops.get(i), Fields.FROM);
			ACell to = RT.getIn(hops.get(i), Fields.TO);
			if (i == 0) sb.append(from);
			sb.append(" -> ").append(to);
		}
		return sb.toString();
	}

	/** The result: status, body and headers of the final response, the final
	 *  {@code url}, and the {@code redirects} taken when there were any. */
	private static AMap<AString, ACell> output(HttpResponse<String> response, URI finalUri, AVector<ACell> trail,
			Map<String, String> redactions) {
		AMap<AString, ACell> output = Maps.of(
			Fields.STATUS, CVMLong.create(response.statusCode()),
			Fields.BODY, Strings.create(response.body()));

		// Convert response headers
		Map<String, List<String>> responseHeaders = response.headers().map();
		AMap<AString, AString> rheaders = Maps.empty();
		for (Map.Entry<String, List<String>> entry : responseHeaders.entrySet()) {
			String key = entry.getKey();
			String value = String.join(", ", entry.getValue());
			rheaders = rheaders.assoc(Strings.create(key), Strings.create(value));
		}
		output = output.assoc(Fields.HEADERS, RT.cvm(rheaders));
		output = output.assoc(Fields.URL, Strings.create(redact(finalUri.toString(), redactions)));
		if (!trail.isEmpty()) output = output.assoc(Fields.REDIRECTS, trail);
		return output;
	}

	/**
	 * A header or query value as text: a string as-is, a number or boolean
	 * printed — so {@code count: 10} works as a caller would expect — and
	 * anything structured refused with a message naming the field, not its
	 * value, which may be a credential.
	 */
	private static String scalar(ACell value, AString field, ACell key) {
		if (value instanceof AString s) return s.toString();
		if (value instanceof CVMLong || value instanceof CVMDouble || value instanceof CVMBool) {
			return value.toString();
		}
		throw new InvalidInputException(field + "." + key
			+ " must be a string, number or boolean");
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> optionalMap(ACell input, AString field) {
		ACell value = RT.getIn(input, field);
		if (value == null) return null;
		if (!(value instanceof AMap<?, ?> map)) {
			throw new InvalidInputException(field + " must be an object");
		}
		return (AMap<AString, ACell>) map;
	}

	/** Inline URL credential placeholder: {s/NAME}, resolved to the stored secret. */
	private static final Pattern URL_SECRET = Pattern.compile("\\{(s/[^}{]+)\\}");

	public static final String URL_SECRET_STRUCTURE = "URL secrets must be in the path or query and preserve the normalized URL";

	/**
	 * Substitutes every {@code {s/NAME}} placeholder in the URL with its
	 * resolved secret after normalising the template. The resolved value must
	 * survive normalisation verbatim, so it can always be redacted —
	 * like {@code bearerSecret}/{@code secretHeaders} do for header values — so
	 * a token keeps whatever literal form the API expects (e.g. Telegram's
	 * {@code <id>:<hash>}). Place a URL secret in the path or query, never the
	 * host: {@link #validateURL} runs on the resolved URL and still governs the
	 * host and scheme, and its diagnostics name only host/scheme, never the path.
	 */
	private String resolveUrlSecrets(String rawUrl, RequestContext ctx, Map<String, String> redactions) {
		Matcher m = URL_SECRET.matcher(rawUrl);
		if (!m.find()) return HTTPURLs.normalize(rawUrl).toString();
		// Normalise the template before resolving credentials. Unique path-safe
		// markers keep placeholder braces out of the URI parser and let dot
		// processing remove an unused placeholder without resolving its secret.
		Map<String, String> placeholders = new LinkedHashMap<>();
		StringBuilder template = new StringBuilder();
		m.reset();
		while (m.find()) {
			String marker = "covia-secret-" + java.util.UUID.randomUUID();
			placeholders.put(marker, m.group());
			m.appendReplacement(template, marker);
		}
		m.appendTail(template);
		URI templateUri = HTTPURLs.normalize(template.toString());
		String destination = templateUri.toString();
		for (String marker : placeholders.keySet()) {
			if (templateUri.getRawAuthority().contains(marker)
					|| (templateUri.getRawFragment() != null && templateUri.getRawFragment().contains(marker))) {
				throw new InvalidInputException(URL_SECRET_STRUCTURE);
			}
			destination = destination.replace(marker, "secret");
		}
		String resolvedUrl = templateUri.toString();
		String reportedUrl = resolvedUrl;
		for (var entry : placeholders.entrySet()) {
			if (!resolvedUrl.contains(entry.getKey())) continue;
			String placeholder = entry.getValue();
			String ref = placeholder.substring(1, placeholder.length() - 1);
			String resolved = resolveSecret(Strings.create(ref), ctx, "url secret", destination);
			if (resolved.isEmpty()) throw new InvalidInputException(URL_SECRET_STRUCTURE);
			redactions.put(resolved, placeholder);
			resolvedUrl = resolvedUrl.replace(entry.getKey(), resolved);
			reportedUrl = reportedUrl.replace(entry.getKey(), placeholder);
		}
		String normalized = HTTPURLs.normalize(resolvedUrl).toString();
		// A credential containing dot segments or encoded unreserved characters
		// must not be transformed into an unredactable fragment in job output.
		if (!redact(normalized, redactions).equals(reportedUrl)) {
			throw new InvalidInputException(URL_SECRET_STRUCTURE);
		}
		return normalized;
	}

	/**
	 * Masks resolved URL secrets back to their {@code {s/NAME}} placeholders
	 * wherever a URL is reported — the final url, the redirect trail, an error
	 * chain — so a credential carried in the URL never persists in a job record
	 * or surfaces in a message. A no-secret request keeps the empty map and this
	 * returns the URL untouched.
	 */
	private static String redact(String url, Map<String, String> redactions) {
		if (redactions.isEmpty()) return url;
		String out = url;
		for (Map.Entry<String, String> e : redactions.entrySet()) {
			out = out.replace(e.getKey(), e.getValue());
		}
		return out;
	}

	/** Resolves a credential reference for the request to {@code destination}:
	 *  the caller's own secret, or another principal's under a {@code secret/use}
	 *  grant whose url caveat, if any, must cover the destination. */
	private String resolveSecret(AString reference, RequestContext ctx, String field, String destination) {
		if (engine == null || ctx == null) {
			throw new IllegalStateException(field + " requires engine and request context");
		}
		return OutboundCredentials.secret(engine, ctx, reference.toString(), field, destination);
	}

}
