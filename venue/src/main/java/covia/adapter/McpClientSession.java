package covia.adapter;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;
import covia.exception.CoviaException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.grid.client.HttpClients;
import covia.venue.RequestContext;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpTransportException;
import io.modelcontextprotocol.spec.McpTransportSessionClosedException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import reactor.core.publisher.Mono;

/**
 * Persistent MCP client session that wraps a {@link McpAsyncClient} for reuse
 * across multiple tool calls to the same server.
 *
 * <p>Sessions are lazily connected on first use and auto-reconnect on failure.
 * Requests of many callers share its {@link Connection}: one that fails takes
 * the connection out of use, and it closes once the others over it have ended.
 * Uses {@link ReentrantLock} instead of {@code synchronized} to avoid pinning
 * virtual threads during network I/O (connection handshake).</p>
 *
 * <p>How long a request waits is its caller's to say, as MCP leaves it to the
 * sender. Connecting and listing wait {@link #REQUEST_LIMIT}. A tool call
 * waits for as long as its tool runs, up to the session's tool call limit,
 * and ends early when the thread waiting for it is interrupted. One that ends
 * unanswered is cancelled at the server ({@code notifications/cancelled}).</p>
 */
public class McpClientSession implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(McpClientSession.class);

	// ========== Failures (ERRORS.md) ==========
	// A server is named by its origin only, since an MCP url often carries a
	// credential in its path or query, and never in its own words. Each takes
	// the server, then the request as one of the request names below.

	/** The request a failure names: listing the server's tools. */
	public static final String TOOLS_LIST = "the tool list request";
	/** The request a failure names: calling one tool, by name. */
	public static final String TOOL_CALL = "the call to tool '%s'";

	public static final String UNREACHABLE = "Could not reach MCP server %s for %s, or it did not answer"
		+ " in time; check the server is running and retry";
	/** A tool call no connection was made for, so the server received nothing. */
	public static final String NOT_SENT = "Could not connect to MCP server %s for %s, so the call was not"
		+ " sent; check the server is running and retry";
	/** A tool call sent and not answered within its limit, the third argument, as {@link #span} words it. */
	public static final String NO_ANSWER = "MCP server %s did not answer %s within %s. The venue stopped waiting"
		+ " and asked the server to cancel the call, but the tool may have run or still be running: do not"
		+ " repeat the call unless that is safe";
	/** A tool call whose connection failed after it was sent. */
	public static final String CONNECTION_LOST = "The connection to MCP server %s failed during %s. The tool may"
		+ " have run or still be running: do not repeat the call unless that is safe";
	/**
	 * A tool call that was sent and answered with an HTTP error, or with what
	 * is not MCP, as a gateway in front of the server answers once it has
	 * given up waiting.
	 */
	public static final String NOT_AN_ANSWER = "MCP server %s, or a gateway in front of it, answered %s with an"
		+ " HTTP error or a response that is not MCP. The tool may have run or still be running: do not repeat"
		+ " the call unless that is safe";
	/**
	 * The {@code errorCode} of a tool call no connection was made for: the
	 * server received nothing, and sending it again is safe. {@code info} has
	 * the {@code server}.
	 */
	public static final String NOT_SENT_CODE = "mcp:not-sent";
	/**
	 * The {@code errorCode} of a tool call that was sent and got no answer: the
	 * connection broke, the call's limit passed, or what came back was an HTTP
	 * error or not MCP. The tool may have run.
	 * {@code info} has the {@code server}.
	 */
	public static final String NO_RESPONSE_CODE = "mcp:no-response";
	public static final String SESSION_LOST = "MCP server %s no longer holds this venue's session for %s;"
		+ " retry to open a new one";
	/** Takes the JSON-RPC error code, an integer the client requires of every error. */
	public static final String JSON_RPC_ERROR = "MCP server %s answered %s with JSON-RPC error %d";
	/** Takes a status note, " (HTTP 401)", or nothing when there is none. */
	public static final String CREDENTIAL_REFUSED = "MCP server %s refused the credential for %s%s;"
		+ " check the token or the secret it comes from";
	/** The {@code errorCode} of a request whose credential the server refused; {@code info} has its {@code server} and {@code httpStatus}. */
	public static final String CREDENTIAL_REFUSED_CODE = "mcp:credential-refused";
	public static final String BAD_ANSWER = "MCP server %s answered %s with an HTTP error or a malformed"
		+ " response; check the url names the exact MCP endpoint (end it with / for a root endpoint)"
		+ " and that the server speaks a supported protocol version";

	/** What ends a wait for the server whose thread was interrupted, as cancelling a tool call's job does. */
	static final String INTERRUPTED = "The wait for an MCP server was interrupted";

	/** How long connecting waits for the server, and any request but a tool call for its answer. */
	static final Duration REQUEST_LIMIT = Duration.ofSeconds(10);
	/** How long a tool call waits for its answer where nothing says otherwise (CONFIG.md, {@code mcp.outboundToolCallTimeout}). */
	public static final Duration TOOL_CALL_LIMIT = Duration.ofMillis(covia.venue.Config.DEFAULT_OUTBOUND_TOOL_CALL_TIMEOUT);

	/** The method of the notification that ends a request its sender no longer waits for. */
	static final String CANCELLED = "notifications/cancelled";
	/** The {@code reason} a cancellation gives for a call that passed its limit. */
	static final String REASON_LIMIT = "The caller stopped waiting";
	/** The {@code reason} a cancellation gives for a call whose own caller cancelled it. */
	static final String REASON_CANCELLED = "The caller cancelled the call";

	private final covia.venue.Engine engine;
	/** In a request's transport context: the caller it is sent for. */
	private static final String CALLER_CONTEXT = "covia.caller";
	private final String serverUrl;
	private final String endpointUrl;
	private final String accessToken;
	private final Duration toolCallLimit;
	private final ReentrantLock lock = new ReentrantLock();

	/** The connection new requests use, or null before the first; one no longer in use is replaced. */
	private volatile Connection connection;
	private volatile long lastActivity = System.currentTimeMillis();
	/** Requests now running over this session. */
	private final AtomicInteger inFlight = new AtomicInteger();
	/** Whether the pool has let this session go: it keeps no connection that nothing uses. */
	private volatile boolean retired = false;

	public McpClientSession(String serverUrl, String accessToken) {
		this(serverUrl, accessToken, null);
	}

	McpClientSession(String serverUrl, String accessToken, covia.venue.Engine engine) {
		this(serverUrl, accessToken, engine, TOOL_CALL_LIMIT);
	}

	/** @param toolCallLimit how long a tool call over this session waits for its answer */
	McpClientSession(String serverUrl, String accessToken, covia.venue.Engine engine, Duration toolCallLimit) {
		this.engine = engine;
		this.serverUrl = serverUrl;
		this.endpointUrl = endpointUrl(serverUrl);
		this.accessToken = accessToken;
		this.toolCallLimit = toolCallLimit;
	}

	static final String URL_REQUIRED = "MCP server URL is required";
	static final String URL_MALFORMED = "MCP server URL is not a valid URL";
	static final String URL_NOT_HTTP = "MCP server must be an HTTP(S) URL. "
		+ "Resolve a venue DID to its HTTP URL before calling this tool";
	static final String URL_FRAGMENT = "MCP server URL must not contain a fragment";

	/**
	 * Normalises a configured MCP server URL to its streamable-HTTP endpoint.
	 * A URL with no path implies {@code /mcp}; any explicit path is retained.
	 * A sole trailing slash therefore expresses an exact root endpoint, while
	 * trailing slashes on non-root paths are ignored. Query parameters are
	 * preserved.
	 */
	static String endpointUrl(String serverUrl) {
		// Refusals never repeat the URL: its path or query may carry a credential
		if (serverUrl == null || serverUrl.isBlank()) {
			throw new IllegalArgumentException(URL_REQUIRED);
		}

		final URI uri;
		try {
			uri = new URI(serverUrl);
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException(URL_MALFORMED, e);
		}

		String scheme = uri.getScheme();
		if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
				|| uri.getHost() == null) {
			throw new IllegalArgumentException(URL_NOT_HTTP);
		}
		if (uri.getFragment() != null) {
			throw new IllegalArgumentException(URL_FRAGMENT);
		}

		String path = uri.getPath();
		if (path == null || path.isEmpty()) {
			path = "/mcp";
		} else {
			while (path.length() > 1 && path.endsWith("/")) {
				path = path.substring(0, path.length() - 1);
			}
		}

		try {
			return new URI(scheme.toLowerCase(Locale.ROOT), uri.getUserInfo(), uri.getHost(),
				uri.getPort(), path, uri.getQuery(), null).toString();
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException("Invalid MCP server URL '" + serverUrl + "': "
				+ e.getMessage(), e);
		}
	}

	/**
	 * One connection to the server, closed when it is out of use and no request
	 * runs over it, so that no request loses it part-way.
	 */
	private static final class Connection {
		private final McpAsyncClient client;
		private final Transport transport;
		private int requests = 0;
		private boolean dropped = false;

		Connection(McpAsyncClient client, Transport transport) {
			this.client = client;
			this.transport = transport;
		}

		/** Keeps this connection for something more its holder starts, which must {@link #release} it too. */
		synchronized void retain() { requests++; }

		/** Takes this connection for a request, which must {@link #release} it; false once it is out of use. */
		synchronized boolean acquire() {
			if (dropped) return false;
			requests++;
			return true;
		}

		void release() {
			synchronized (this) {
				if (--requests > 0 || !dropped) return;
			}
			closeQuietly(client);
		}

		/** Takes this connection out of use, for new requests to open another. */
		void drop() {
			synchronized (this) {
				if (dropped) return;
				dropped = true;
				if (requests > 0) return;
			}
			closeQuietly(client);
		}

		/** Closes this connection now, whatever is running over it. */
		void close() {
			synchronized (this) { dropped = true; }
			closeQuietly(client);
		}

		synchronized boolean inUse() { return !dropped; }
	}

	/** What became of one request's tool call, which {@link Transport} notes. */
	private static final class Sent {
		/** The id the call was sent under, or null if it never reached the connection. */
		volatile Object id;
		/** How the server took the call, once that is known: null when it accepted it, else why it did not. */
		final CompletableFuture<Throwable> taken = new CompletableFuture<>();

		/** Whether the server refused the call unrun, as one sent in a session it no longer holds. */
		boolean refusedUnrun() {
			// Known by the time the SDK has ended the request, or just after
			Throwable refusal = taken.completeOnTimeout(null, 1, java.util.concurrent.TimeUnit.SECONDS).join();
			return refusal != null && find(refusal, McpTransportSessionNotFoundException.class) != null;
		}
	}

	/**
	 * Runs one request over this session, connecting first if need be, and
	 * waits {@link #REQUEST_LIMIT} for its answer.
	 *
	 * @param what the request, as a failure names it: {@link #TOOLS_LIST}
	 */
	public <T> T request(RequestContext ctx, String what, Function<McpAsyncClient, Mono<T>> request) {
		return run(ctx, what, null, client -> request.apply(client).timeout(REQUEST_LIMIT));
	}

	/** As {@link #request(RequestContext, String, Function)}, for no caller: nothing checks where it goes. */
	<T> T request(String what, Function<McpAsyncClient, Mono<T>> request) {
		return request(null, what, request);
	}

	/** Lists the server's tools, waiting {@link #REQUEST_LIMIT} for each page of them. */
	public List<Tool> listTools(RequestContext ctx) {
		return run(ctx, TOOLS_LIST, null, client -> client.listTools(McpSchema.FIRST_PAGE).timeout(REQUEST_LIMIT)
			.expand(page -> {
				String next = page.nextCursor();
				return (next == null || next.isEmpty()) ? Mono.empty() : client.listTools(next).timeout(REQUEST_LIMIT);
			})
			.flatMapIterable(McpSchema.ListToolsResult::tools)
			.collectList());
	}

	/**
	 * Calls a tool and waits for its answer for as long as the tool runs, up to
	 * this session's tool call limit. Interrupting the waiting thread ends the
	 * wait with a {@link CancellationException}. A call that ends unanswered
	 * either way is cancelled at the server, which may stop the tool or not.
	 */
	public CallToolResult callTool(RequestContext ctx, CallToolRequest call) {
		return run(ctx, TOOL_CALL.formatted(call.name()), toolCallLimit,
			client -> client.callTool(call).timeout(toolCallLimit));
	}

	/**
	 * Runs one request over this session, connecting first if need be. A
	 * failure is reported as the Covia type for it ({@link #failure}). One
	 * from the connection or the server drops the connection, so the next
	 * request reconnects, while requests running over it finish; the venue's own refusal of this caller, such as its
	 * outbound check, sends nothing and leaves the connection to the other
	 * callers sharing it, whose requests may be in flight, and so does a caller
	 * that stops waiting.
	 *
	 * @param callLimit a tool call's limit, or null for a request that changes nothing at the server
	 */
	private <T> T run(RequestContext ctx, String what, Duration callLimit, Function<McpAsyncClient, Mono<T>> request) {
		inFlight.incrementAndGet();
		try {
			Connection used = connected(ctx, what, callLimit);
			Sent sent = new Sent();
			try {
				return await(request.apply(used.client).contextWrite(context -> transportContext(context, ctx).put(Sent.class, sent)));
			} catch (CancellationException e) {
				cancelAtServer(used, sent, ctx, REASON_CANCELLED);
				throw e;
			} catch (RuntimeException e) {
				if (find(e, TimeoutException.class) != null) cancelAtServer(used, sent, ctx, REASON_LIMIT);
				if (find(e, CoviaException.class) == null) used.drop();
				if (used.transport.sessionLost && e.getClass() == RuntimeException.class && e.getCause() == null) {
					throw sessionLost(what, callLimit != null && sent.id != null && !sent.refusedUnrun(), e);
				}
				throw failure(serverUrl, what, callLimit, sent.id != null, e);
			} finally {
				if (retired) used.drop();
				used.release();
			}
		} finally {
			touch();
			inFlight.decrementAndGet();
		}
	}

	/**
	 * What a request reports that ended because the server no longer holds
	 * this connection's session, as after it restarts. The SDK ends every
	 * request of such a session with a {@code RuntimeException} of no type or
	 * cause, the one in flight as well as the one the server refused.
	 *
	 * @param mayHaveRun whether it is a tool call the server had accepted
	 */
	private RuntimeException sessionLost(String what, boolean mayHaveRun, RuntimeException e) {
		String at = at(serverUrl);
		CoviaException failure = mayHaveRun
			? new UnavailableException(CONNECTION_LOST.formatted(at, what))
				.recording(NO_RESPONSE_CODE, Maps.of(Fields.SERVER, Strings.create(at)))
			: new UnavailableException(SESSION_LOST.formatted(at, what));
		failure.initCause(e);
		return failure;
	}

	/** The server as a failure names it: its origin only, since an MCP url often carries a credential. */
	private static String at(String serverUrl) {
		String origin = AAdapter.origin(serverUrl);
		return (origin != null) ? origin : "(no host)";
	}

	/**
	 * Waits for an answer on this thread. Interrupting the thread stops the
	 * request and ends the wait with a {@link CancellationException}.
	 */
	private static <T> T await(Mono<T> answer) {
		CompletableFuture<T> pending = answer.toFuture();
		try {
			return pending.get();
		} catch (InterruptedException e) {
			pending.cancel(true);
			Thread.currentThread().interrupt();
			throw new CancellationException(INTERRUPTED);
		} catch (ExecutionException e) {
			if (e.getCause() instanceof RuntimeException failure) throw failure;
			if (e.getCause() instanceof Error error) throw error;
			throw new RuntimeException(e.getCause());
		}
	}

	/** Adds the caller a request is sent for, which the SDK hands to this session's request customizer. */
	private static reactor.util.context.Context transportContext(reactor.util.context.Context context, RequestContext ctx) {
		return context.put(McpTransportContext.KEY, (ctx == null) ? McpTransportContext.EMPTY
			: McpTransportContext.create(Map.of(CALLER_CONTEXT, ctx)));
	}

	/**
	 * Tells the server that nobody waits any longer for a tool call it was
	 * sent, as MCP asks of a sender that stops waiting. The connection stays
	 * open until the notification has gone or {@link #REQUEST_LIMIT} has passed.
	 */
	private void cancelAtServer(Connection used, Sent sent, RequestContext ctx, String reason) {
		Object id = sent.id;
		if (id == null) return; // the call never reached the transport
		McpSchema.InitializeResult session = used.client.getCurrentInitializationResult();
		used.retain();
		used.transport.sendMessage(new McpSchema.JSONRPCNotification(CANCELLED, Map.of("requestId", id, "reason", reason)))
			.timeout(REQUEST_LIMIT)
			.contextWrite(context -> {
				context = transportContext(context, ctx);
				return (session == null) ? context
					: context.put(McpAsyncClient.NEGOTIATED_PROTOCOL_VERSION, session.protocolVersion());
			})
			.doFinally(signal -> used.release())
			.subscribe(gone -> { }, e -> log.debug("Could not cancel a tool call at MCP server {}", AAdapter.origin(serverUrl), e));
	}

	/**
	 * The connection, taken for a request: the one in use, or a new one. A
	 * request waits here while another connects, and interrupting its thread
	 * ends that wait with a {@link CancellationException}, so a request that
	 * was cancelled before it had a connection is never sent.
	 */
	private Connection connected(RequestContext ctx, String what, Duration callLimit) {
		try {
			lock.lockInterruptibly();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new CancellationException(INTERRUPTED);
		}
		try {
			Connection current = connection;
			if (current != null && current.acquire()) return current;
			try {
				current = connect(ctx);
			} catch (RuntimeException e) {
				throw failure(serverUrl, what, callLimit, false, e);
			}
			current.acquire();
			connection = current;
			return current;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * What a failed request to the MCP server at {@code serverUrl} reports
	 * (ERRORS.md): a JSON-RPC error, an HTTP error or a malformed answer is
	 * {@link ResponseException}, quoting at most the JSON-RPC error code; an
	 * unreachable or silent server, or a lost session, is
	 * {@link UnavailableException}. The server's own text is never quoted.
	 * Anything else passes on as the venue fault it is.
	 *
	 * @param what the request, as the reason names it
	 */
	static RuntimeException failure(String serverUrl, String what, RuntimeException e) {
		return failure(serverUrl, what, null, false, e);
	}

	/**
	 * As {@link #failure(String, String, RuntimeException)}, for a tool call as
	 * well, whose failure says whether the tool may have run: one the server
	 * never received is {@link #NOT_SENT_CODE}, and one it was sent and did
	 * not answer is {@link #NO_RESPONSE_CODE}, an HTTP error or a malformed
	 * answer to it included.
	 *
	 * @param callLimit a tool call's limit, or null for a request that changes nothing at the server
	 * @param sent whether a tool call was handed to the connection
	 */
	static RuntimeException failure(String serverUrl, String what, Duration callLimit, boolean sent, RuntimeException e) {
		CoviaException expected = find(e, CoviaException.class);
		if (expected != null) return expected;
		String at = at(serverUrl);
		McpError rpc = find(e, McpError.class);
		McpHttpClientTransportAuthorizationException refused =
			find(e, McpHttpClientTransportAuthorizationException.class);
		RuntimeException failure;
		if (rpc != null) {
			failure = new ResponseException(JSON_RPC_ERROR.formatted(at, what, rpc.getJsonRpcError().code()));
		} else if (refused != null) {
			String status = (refused.getResponseInfo() != null)
				? " (HTTP " + refused.getResponseInfo().statusCode() + ")" : "";
			AMap<AString, ACell> info = Maps.of(Fields.SERVER, Strings.create(at));
			if (refused.getResponseInfo() != null) {
				info = info.assoc(Fields.HTTP_STATUS, CVMLong.create(refused.getResponseInfo().statusCode()));
			}
			failure = new ResponseException(CREDENTIAL_REFUSED.formatted(at, what, status))
				.recording(CREDENTIAL_REFUSED_CODE, info);
		} else if (find(e, McpTransportSessionNotFoundException.class) != null
				|| find(e, McpTransportSessionClosedException.class) != null) {
			failure = new UnavailableException(SESSION_LOST.formatted(at, what));
		} else if (find(e, McpTransportException.class) != null) {
			// The session opened at this url, so an answer like this to a call
			// that was sent says nothing of whether the tool ran.
			failure = (callLimit != null && sent)
				? new UnavailableException(NOT_AN_ANSWER.formatted(at, what))
					.recording(NO_RESPONSE_CODE, Maps.of(Fields.SERVER, Strings.create(at)))
				: new ResponseException(BAD_ANSWER.formatted(at, what));
		} else if (find(e, java.io.IOException.class) != null
				|| find(e, TimeoutException.class) != null
				|| find(e, java.nio.channels.UnresolvedAddressException.class) != null) {
			// Reactor and the client wrap these in bare RuntimeExceptions.
			AMap<AString, ACell> info = Maps.of(Fields.SERVER, Strings.create(at));
			if (callLimit == null) {
				failure = new UnavailableException(UNREACHABLE.formatted(at, what));
			} else if (!sent || neverConnected(e)) {
				failure = new UnavailableException(NOT_SENT.formatted(at, what)).recording(NOT_SENT_CODE, info);
			} else if (find(e, TimeoutException.class) != null) {
				failure = new UnavailableException(NO_ANSWER.formatted(at, what, span(callLimit)))
					.recording(NO_RESPONSE_CODE, info);
			} else {
				failure = new UnavailableException(CONNECTION_LOST.formatted(at, what)).recording(NO_RESPONSE_CODE, info);
			}
		} else {
			return e;
		}
		failure.initCause(e);
		return failure;
	}

	/** Whether no connection was made, so the server received nothing: refused, no route, no such host, or no connect in time. */
	private static boolean neverConnected(Throwable e) {
		return find(e, java.net.ConnectException.class) != null
			|| find(e, java.net.NoRouteToHostException.class) != null
			|| find(e, java.net.UnknownHostException.class) != null
			|| find(e, java.net.http.HttpConnectTimeoutException.class) != null
			|| find(e, java.nio.channels.UnresolvedAddressException.class) != null;
	}

	/** A length of time in words, in the largest unit that gives a whole number: "1 hour", "90 seconds". */
	static String span(Duration time) {
		long ms = time.toMillis();
		if (ms % 3_600_000 == 0) return count(ms / 3_600_000, "hour");
		if (ms % 60_000 == 0) return count(ms / 60_000, "minute");
		if (ms % 1_000 == 0) return count(ms / 1_000, "second");
		return ms + " ms";
	}

	private static String count(long number, String unit) {
		return number + " " + unit + ((number == 1) ? "" : "s");
	}

	private static <T extends Throwable> T find(Throwable e, Class<T> type) {
		for (Throwable t = e; t != null; t = (t.getCause() != t) ? t.getCause() : null) {
			if (type.isInstance(t)) return type.cast(t);
		}
		return null;
	}

	/**
	 * Per-request customizer that attaches {@code Authorization: Bearer <token>}
	 * to every outbound MCP HTTP request when a non-blank access token is
	 * configured, and leaves the request untouched otherwise.
	 *
	 * <p>mcp 2.0 replaced {@code customizeRequest(Consumer<HttpRequest.Builder>)}
	 * with {@link McpSyncHttpClientRequestCustomizer}, invoked per request.
	 * Factored out (package-private) so the auth contract can be unit-tested
	 * without opening a network connection — see {@code McpClientSessionTest}.</p>
	 *
	 * @param accessToken bearer token to attach; null/blank means no auth header
	 * @return a request customizer applying the above rule
	 */
	static McpSyncHttpClientRequestCustomizer bearerAuthCustomizer(String accessToken) {
		return (builder, method, endpoint, body, context) -> {
			if (accessToken != null && !accessToken.isEmpty()) {
				builder.header("Authorization", "Bearer " + accessToken);
			}
		};
	}

	/**
	 * The transport of one connection. It notes what the SDK keeps to itself:
	 * the id each tool call is sent under and how the server took it, so that
	 * a call nobody waits for any longer can be cancelled at the server, and
	 * whether the server has said it no longer holds the session.
	 */
	private static final class Transport implements McpClientTransport {
		private final McpClientTransport to;
		/** Whether the server has refused a request for a session it does not hold. */
		volatile boolean sessionLost = false;

		Transport(McpClientTransport to) { this.to = to; }

		@Override public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
			if (!(message instanceof McpSchema.JSONRPCRequest request)
					|| !McpSchema.METHOD_TOOLS_CALL.equals(request.method())) return to.sendMessage(message);
			return Mono.deferContextual(context -> {
				Sent sent = context.getOrDefault(Sent.class, null);
				if (sent == null) return to.sendMessage(message);
				sent.id = request.id();
				return to.sendMessage(message)
					.doOnSuccess(accepted -> sent.taken.complete(null))
					.doOnError(sent.taken::complete)
					.doOnCancel(() -> sent.taken.complete(null));
			});
		}

		@Override public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
			return to.connect(handler);
		}
		@Override public void setExceptionHandler(Consumer<Throwable> handler) {
			to.setExceptionHandler(e -> {
				if (e instanceof McpTransportSessionNotFoundException) sessionLost = true;
				handler.accept(e);
			});
		}
		@Override public Mono<Void> closeGracefully() { return to.closeGracefully(); }
		@Override public void close() { to.close(); }
		@Override public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) { return to.unmarshalFrom(data, typeRef); }
		@Override public List<String> protocolVersions() { return to.protocolVersions(); }
	}

	private Connection connect(RequestContext ctx) {
		Transport transport = new Transport(HttpClientStreamableHttpTransport.builder(endpointUrl)
				.clientBuilder(HttpClients.newBuilder().version(HttpClient.Version.HTTP_1_1))
				.httpRequestCustomizer((builder, method, endpoint, body, context) -> {
					if (engine != null) engine.requireOutboundHttp(
						(RequestContext) context.get(CALLER_CONTEXT), method, endpoint.toString());
					bearerAuthCustomizer(accessToken).customize(builder, method, endpoint, body, context);
				})
				.build());
		// The client's own limit is one for every request, so it is the longest
		// any may wait: each request is given its own where it is made.
		McpAsyncClient client = McpClient.async(transport)
				.requestTimeout((toolCallLimit.compareTo(REQUEST_LIMIT) > 0) ? toolCallLimit : REQUEST_LIMIT)
				.initializationTimeout(REQUEST_LIMIT)
				.build();
		try {
			await(client.initialize().timeout(REQUEST_LIMIT).contextWrite(context -> transportContext(context, ctx)));
		} catch (RuntimeException | Error e) {
			closeQuietly(client);
			throw e;
		}
		log.debug("MCP client session connected to {}", serverUrl);
		return new Connection(client, transport);
	}

	/** Notes a use of this session now. */
	void touch() {
		lastActivity = System.currentTimeMillis();
	}

	/** Whether nothing has used this session since {@code time}, and nothing is using it now. */
	boolean idleSince(long time) {
		return inFlight.get() == 0 && lastActivity <= time;
	}

	/** The endpoint this session is with, as {@link #endpointUrl(String)} gives it. */
	String getEndpointUrl() {
		return endpointUrl;
	}

	/** Closes this session's connection once no request is running over it. */
	void retire() {
		retired = true;
		Connection current = connection;
		if (current != null) current.drop();
	}

	/** Whether this session holds a connection for new requests. */
	boolean isConnected() {
		Connection current = connection;
		return current != null && current.inUse();
	}

	private static void closeQuietly(McpAsyncClient client) {
		try {
			client.close();
		} catch (Exception e) {
			log.debug("Error closing MCP client session", e);
		}
	}

	/** Closes the connection now, whatever is running over it. */
	@Override
	public void close() {
		lock.lock();
		try {
			Connection current = connection;
			if (current == null) return;
			current.close();
			log.debug("MCP client session closed for {}", serverUrl);
		} finally {
			lock.unlock();
		}
	}
}
