package covia.adapter;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.exception.CoviaException;
import covia.exception.InvalidDefinitionException;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.adapter.token.AccessToken;
import covia.adapter.token.TokenAccessPoint;
import covia.adapter.token.TokenAdapter;
import covia.api.Abilities;
import covia.lattice.CoviaPath;
import covia.venue.Credentials;
import covia.venue.Engine;
import covia.venue.RequestContext;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;

public class MCPAdapter extends AAdapter implements TokenAccessPoint {

	public static final Logger log=LoggerFactory.getLogger(MCPAdapter.class);

	/** Persistent client sessions keyed by "serverUrl|token" */
	private final ConcurrentHashMap<String, McpClientSession> clientSessions = new ConcurrentHashMap<>();

	/** How long a pooled session may go unused before it is closed. */
	static final long SESSION_IDLE_MS = 5 * 60_000L;
	/** Whether a sweep of idle sessions is due: one is, for as long as any session is pooled. */
	private final AtomicBoolean sweepDue = new AtomicBoolean();

	public  Hash TOOL_CALL;
	public  Hash TOOLS_LIST;

	@Override
	public String getName() {
		return "mcp";
	}
	
	@Override
	public String getDescription() {
		return "A Model Context Protocol (MCP) adapter that enables seamless integration with MCP-compatible AI models and tools. " +
			   "Provides standardised communication protocols for AI agents to interact with external systems and services. " +
			   "Essential for building sophisticated AI workflows and connecting with modern AI development ecosystems.";
	}
	
	@Override
	protected void installAssets() {
		// The adapter's own skill: v/skills/mcp lives and dies with this adapter.
		installSkill("ops-tools/mcp", "/skills/mcp.json");
		installSkill("ops-tools/mcp-tokens", "/skills/mcp-tokens.json");
		TOOL_CALL  = installAsset("mcp/tools-call", "/adapters/mcp/toolCall.json");
		TOOLS_LIST = installAsset("mcp/tools-list", "/adapters/mcp/toolList.json");
		installAsset("mcp/add-server",    "/adapters/mcp/addServer.json");
		installAsset("mcp/add-tool",      "/adapters/mcp/addTool.json");
		installAsset("mcp/remove-server", "/adapters/mcp/removeServer.json");
		installAsset("mcp/refresh",       "/adapters/mcp/refresh.json");
		installAsset("mcp/create-token",  "/adapters/mcp/createToken.json");
		installAsset("mcp/update-token",  "/adapters/mcp/updateToken.json");
		installAsset("mcp/delete-token",  "/adapters/mcp/deleteToken.json");
		installAsset("mcp/list-tokens",   "/adapters/mcp/listTokens.json");
		installAsset("mcp/get-token",     "/adapters/mcp/getToken.json");
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		// getSubOperation returns everything after "mcp:", e.g. "tools:call" or "tools:list"
		String subOp = getSubOperation(meta);
		if (subOp == null) {
			throw new InvalidDefinitionException("Insufficient specification for MCP operation");
		}

		String[] subParts = subOp.split(":");
		String feature = subParts[0];

		if (feature.equals("tools")) {
			if (subParts.length < 2) {
				throw new InvalidDefinitionException("MCP tools operation requires function (call/list)");
			}
			String function = subParts[1];

			if (function.equals("call")) {
				// Standard MCP tool call. It waits for as long as the tool runs, so
				// cancelling its future, as cancelling its job does, ends the wait.
				return interruptible(() -> {
					// Remote tool name is from input if provided
					AString remoteToolName=RT.getIn(input, Fields.TOOL_NAME);

					// Extract operation name from "mcp:tools:call:operationName" format
					if ((remoteToolName==null)&&(subParts.length>=3)) {
						remoteToolName=Strings.create(subParts[2]);
					}

					// Fallback: see if "remoteToolName" is specified in operation
					if (remoteToolName==null) {
						remoteToolName=RT.getIn(meta, Fields.OPERATION,Fields.REMOTE_TOOL_NAME);
					}

					if (remoteToolName==null) {
						throw new InvalidInputException("No remote tool name provided (either in input or operation metadata)");
					}

					// Get MCP server URL from metadata or input
					AString serverUrl =getServerUrl(meta, input);
					if (serverUrl == null) {
						throw new InvalidInputException("No server URL provided in input (or asset metadata fallback)");
					}
					// The caller may name the server: the same outbound policy as http.
					serverUrl = Strings.create(engine.outboundUrl(ctx, serverUrl.toString()));

					// Bridged form (#80): when the OPERATION metadata pins the
					// remote tool, the op's declared input IS the tool's own
					// schema — the whole invocation input is the arguments.
					// The generic tools-call op keeps the wrapped
					// {server, toolName, arguments} form; explicit
					// input.arguments always wins for back-compat.
					AMap<AString,ACell> toolArguments=RT.getIn(input, Fields.ARGUMENTS);
					boolean toolsOwnInput = toolArguments == null
						&& RT.getIn(meta, Fields.OPERATION, Fields.REMOTE_TOOL_NAME) != null;
					if (toolsOwnInput) {
						toolArguments = (input instanceof AMap)
							? (AMap<AString,ACell>) input : Maps.empty();
					}
					if (toolArguments == null) {
						throw new InvalidInputException("Tool call requires arguments as a JSON object");
					}

					// Access token: the input's bearer wins; else the operation
					// metadata's auth reference (secret ref, possibly
					// DID-qualified) resolved at call time — never persisted
					// as a raw value in the bridged asset.
					String bearer = inputBearer(ctx, input, serverUrl, toolsOwnInput);
					String accessToken = (bearer != null) ? bearer
						: resolveAuthRef(ctx, RT.ensureString(
							RT.getIn(meta, Fields.OPERATION, K_AUTH)), serverUrl);

					// Make the MCP tool call
					return callMCPTool(ctx, serverUrl, remoteToolName.toString(), toolArguments, accessToken);
				});

			} else if (function.equals("list")) {
				// List available MCP tools
				return CompletableFuture.supplyAsync(() -> {
					// Get MCP server URL from metadata or input
					AString serverUrl = getServerUrl(meta, input);
					if (serverUrl == null) {
						throw new InvalidInputException("No server URL provided in input (or asset metadata fallback)");
					}
					serverUrl = Strings.create(engine.outboundUrl(ctx, serverUrl.toString()));

					// List the MCP tools, with the input's bearer if it names one
					return listMCPTools(ctx, serverUrl, inputBearer(ctx, input, serverUrl, false));
				}, VIRTUAL_EXECUTOR);
			} else {
				throw new UnsupportedException("Unsupported tools function: " + function);
			}
		} else if (feature.equals("server")) {
			// Server bridging (#80): register / refresh / remove external MCP
			// servers whose tools materialise as ordinary catalog operations.
			if (subParts.length < 2) {
				throw new InvalidDefinitionException("MCP server operation requires function (add/remove/refresh)");
			}
			String function = subParts[1];
			return CompletableFuture.supplyAsync(() -> switch (function) {
				case "add" -> handleAddServer(ctx, input);
				case "remove" -> handleRemoveServer(ctx, input);
				case "refresh" -> handleRefresh(ctx, input);
				default -> throw new UnsupportedException(
					"Unsupported server function: " + function);
			}, VIRTUAL_EXECUTOR);
		} else if (feature.equals("tool")) {
			// Tool-level bridging (#80): curate individual tools from any
			// server at any catalog path — the tool is the entity, the server
			// is just where it happens to live.
			if (subParts.length < 2) {
				throw new InvalidDefinitionException("MCP tool operation requires function (add)");
			}
			String function = subParts[1];
			return CompletableFuture.supplyAsync(() -> switch (function) {
				case "add" -> handleAddTool(ctx, input);
				default -> throw new UnsupportedException(
					"Unsupported tool function: " + function);
			}, VIRTUAL_EXECUTOR);
		} else if (feature.equals("token")) {
			// Access tokens accepted at the venue's own /mcp endpoint alone (ACCESS_TOKENS.md).
			if (subParts.length < 2) {
				throw new InvalidDefinitionException("MCP token operation requires function (create/update/delete/list/get)");
			}
			String function = subParts[1];
			return CompletableFuture.supplyAsync(() -> switch (function) {
				case "create" -> handleCreateToken(ctx, input);
				case "update" -> handleUpdateToken(ctx, input);
				case "delete" -> handleDeleteToken(ctx, input);
				case "list" -> handleListTokens(ctx);
				case "get" -> handleGetToken(ctx, input);
				default -> throw new UnsupportedException(
					"Unsupported token function: " + function);
			}, VIRTUAL_EXECUTOR);
		} else {
			throw new UnsupportedException("Unsupported MCP feature: " + feature);
		}
	}

	/**
	 * Runs {@code work} on a thread of its own. Cancelling the future this
	 * returns interrupts that thread, which {@code CompletableFuture.supplyAsync}
	 * would not, so work that waits on a server stops waiting.
	 */
	private static CompletableFuture<ACell> interruptible(Supplier<ACell> work) {
		CompletableFuture<ACell> pending = new CompletableFuture<>();
		Future<?> worker = VIRTUAL_EXECUTOR.submit(() -> {
			try {
				pending.complete(work.get());
			} catch (Throwable t) {
				pending.completeExceptionally(t);
			}
		});
		pending.whenComplete((result, failure) -> {
			if (pending.isCancelled()) worker.cancel(true);
		});
		return pending;
	}

	/**
	 * Extracts the MCP server URL from metadata or input parameters.
	 */
	private AString getServerUrl(AMap<AString, ACell> meta, ACell input) {
		// First try to get from input parameters
		AString url = RT.ensureString(RT.getIn(input, Fields.SERVER));
		if (url != null) return checkedUrl(url, InvalidInputException::new);

		// Then check metadata — the operation block (bridged ops, #80), then
		// the legacy top-level position.
		if (meta != null) {
			url = RT.ensureString(RT.getIn(meta, Fields.OPERATION, Fields.SERVER));
			if (url != null) return checkedUrl(url, InvalidDefinitionException::new);
			url = RT.ensureString(meta.get(Fields.SERVER));
			if (url != null) return checkedUrl(url, InvalidDefinitionException::new);
		}

		return null;
	}

	/**
	 * A server URL that names an MCP endpoint. {@link McpClientSession} refuses
	 * a malformed one without knowing where it came from; {@code refusal} says
	 * whose it is to fix: the call's input, or a stored definition (a bridged
	 * operation or a server registration).
	 */
	private static AString checkedUrl(AString url,
			java.util.function.BiFunction<String, Throwable, ? extends CoviaException> refusal) {
		try {
			McpClientSession.endpointUrl(url.toString());
			return url;
		} catch (IllegalArgumentException e) {
			throw refusal.apply(e.getMessage(), e);
		}
	}

	/** Refusal: a tools call or list given both forms of the bearer. */
	public static final String BEARER_BOTH = "Give the bearer as token or as bearerSecret, not both";
	/** Refusal: a {@code bearerSecret} that is not a secret reference. */
	public static final String BEARER_SECRET_INVALID = "bearerSecret must be a secret reference: s/NAME, or did:.../s/NAME "
		+ "(u:<user>/s/NAME for a user of this venue) under a secret/use grant";
	/** Refusal: a {@code bearerSecret} naming no stored secret. */
	public static final String BEARER_SECRET_NOT_FOUND = "No secret %s to send as the bearer";

	/** Refusal: an {@code auth} naming a connected account; {@code %s} is the reference. */
	public static final String AUTH_CONNECTION_UNSUPPORTED = "MCP auth can't use a connected account (%s);"
		+ " store the token as a secret and give s/<name>";

	/**
	 * The bearer a tools call or list names in its input: {@code token}, the
	 * bearer itself, or {@code bearerSecret}, a secret holding it, used with
	 * the caller's authority for this call and sent only to {@code serverUrl}.
	 * Null when the input names neither.
	 *
	 * @param toolsOwnInput whether the input is a bridged tool's arguments, where
	 *        a field of either name that isn't text is the tool's own
	 */
	private String inputBearer(RequestContext ctx, ACell input, AString serverUrl, boolean toolsOwnInput) {
		AString token = toolsOwnInput ? RT.ensureString(RT.getIn(input, Fields.TOKEN)) : Credentials.input(input, Fields.TOKEN);
		AString secret = toolsOwnInput ? RT.ensureString(RT.getIn(input, Fields.BEARER_SECRET)) : Credentials.input(input, Fields.BEARER_SECRET);
		if (token != null && secret != null) throw new InvalidInputException(BEARER_BOTH);
		if (secret == null) return (token == null) ? null : Credentials.sendable(token.toString(), null);
		String ref = secret.toString();
		if (!Engine.isSecretRef(ref)) throw new InvalidInputException(BEARER_SECRET_INVALID);
		String value = engine.resolveSecret(ref, ctx, serverUrl.toString());
		if (value == null) throw new NotFoundException(BEARER_SECRET_NOT_FOUND.formatted(Credentials.shown(ref)), ref);
		return Credentials.sendable(value, ref);
	}

	/**
	 * Resolves an operation-metadata auth reference to an access token (#80).
	 * Accepted forms:
	 * <ul>
	 *   <li>{@code s/NAME} / {@code /s/NAME} — resolved in the CALLER's secret
	 *       store (per-caller credentials for a shared bridge)</li>
	 *   <li>{@code did:…/s/NAME} — DID-qualified secret location, resolved in
	 *       that identity's store under a {@code secret/use} grant to the
	 *       caller, which may be bound to the server url ({@code nb.url}).</li>
	 *   <li>anything else — treated as a literal token (works, discouraged —
	 *       same stance as raw {@code apiKey} in agent config)</li>
	 * </ul>
	 * A connected account, {@code oauth/<provider>}, is refused, not sent as if
	 * it were a token.
	 *
	 * Fail-closed: a reference that names a missing secret throws rather than
	 * silently connecting unauthenticated.
	 */
	String resolveAuthRef(RequestContext ctx, AString auth, AString serverUrl) {
		if (auth == null) return null;
		String ref = auth.toString();
		if (ref.startsWith(TokenSource.PREFIX)) {
			throw new UnsupportedException(AUTH_CONNECTION_UNSUPPORTED.formatted(ref));
		}
		if (!Engine.isSecretRef(ref)) return Credentials.sendable(ref, null); // literal token
		String value = engine.resolveSecret(ref, ctx, serverUrl != null ? serverUrl.toString() : null);
		if (value == null) throw new NotFoundException("MCP server auth secret not found: " + ref, ref);
		return Credentials.sendable(value, ref);
	}
	
	/**
	 * Get or create a persistent session for the given server URL and token.
	 * It is pooled until it goes unused for {@link #SESSION_IDLE_MS}, or its
	 * server is removed or refreshed.
	 */
	McpClientSession getOrConnect(String serverUrl, String accessToken) {
		String endpointUrl = McpClientSession.endpointUrl(serverUrl);
		String key = endpointUrl + "|" + (accessToken != null ? accessToken : "");
		McpClientSession session = clientSessions.compute(key, (k, pooled) -> {
			McpClientSession s = (pooled != null) ? pooled : new McpClientSession(endpointUrl, accessToken, engine,
				Duration.ofMillis(engine.config().getMCPOutboundToolCallTimeout()));
			s.touch();
			return s;
		});
		scheduleSweep();
		return session;
	}

	private void scheduleSweep() {
		if (!sweepDue.compareAndSet(false, true)) return;
		CompletableFuture.delayedExecutor(SESSION_IDLE_MS, TimeUnit.MILLISECONDS, VIRTUAL_EXECUTOR).execute(() -> {
			sweepDue.set(false);
			evictIdleSessions(System.currentTimeMillis());
			if (!clientSessions.isEmpty()) scheduleSweep();
		});
	}

	/** Closes the pooled sessions that nothing has used for {@link #SESSION_IDLE_MS} at {@code now}. */
	void evictIdleSessions(long now) {
		evictSessions(session -> session.idleSince(now - SESSION_IDLE_MS));
	}

	/**
	 * Closes the pooled sessions with one server, whoever's token they hold: a
	 * request in flight finishes first, and the next one connects again.
	 */
	private void evictServerSessions(AString serverUrl) {
		String endpointUrl;
		try {
			endpointUrl = McpClientSession.endpointUrl(serverUrl.toString());
		} catch (IllegalArgumentException e) {
			return; // no session could have been opened with it
		}
		evictSessions(session -> endpointUrl.equals(session.getEndpointUrl()));
	}

	private void evictSessions(Predicate<McpClientSession> which) {
		for (String key : clientSessions.keySet()) {
			McpClientSession[] evicted = new McpClientSession[1];
			clientSessions.computeIfPresent(key, (k, session) -> {
				if (!which.test(session)) return session;
				evicted[0] = session;
				return null;
			});
			// Closing talks to the server, so it is done outside the map's lock
			if (evicted[0] != null) evicted[0].retire();
		}
	}

	/** The number of pooled sessions with one server. */
	long sessionCount(String serverUrl) {
		String endpointUrl = McpClientSession.endpointUrl(serverUrl);
		return clientSessions.values().stream().filter(s -> endpointUrl.equals(s.getEndpointUrl())).count();
	}

	/**
	 * Makes an MCP tool call to the specified server using a persistent session.
	 *
	 * <p>Failure surfacing is designed for LLM consumption (agents call bridged
	 * tools directly): a transport or protocol failure is the Covia type for
	 * it, naming the server and the tool and never quoting the server
	 * ({@link McpClientSession#failure}); a tool-level error ({@code isError:
	 * true} per the MCP spec) fails the job with the remote error text so the
	 * model can self-correct — never a silent success with an error-shaped
	 * payload.</p>
	 *
	 * @param serverUrl MCP server URL
	 * @param toolName Tool name to call
	 * @param input Tool arguments
	 * @param accessToken Optional access token
	 */
	public ACell callMCPTool(RequestContext ctx, AString serverUrl, String toolName, ACell input, String accessToken) {
		McpClientSession session = getOrConnect(serverUrl.toString(), accessToken);

		@SuppressWarnings("unchecked")
		CallToolRequest request = CallToolRequest.builder(toolName)
			.arguments((Map<String,Object>)JSON.json(RT.castMap(input)))
			.build();

		CallToolResult response = session.callTool(ctx, request);

		// Tool-level error: the session is healthy, the TOOL reported failure.
		String err = errorText(response);
		if (err != null) {
			throw new JobFailedException("MCP tool '" + toolName + "' reported an error: " + err);
		}
		return successValue(response);
	}

	/**
	 * Extracts the error text from an MCP tool result, or null when the result
	 * is not an error. Best-effort: prefers {@code structuredContent.message},
	 * falls back to concatenated text content blocks.
	 */
	static String errorText(CallToolResult response) {
		if (!Boolean.TRUE.equals(response.isError())) return null;
		Object structured = response.structuredContent();
		if (structured instanceof Map<?, ?> m) {
			Object msg = m.get("message");
			if (msg != null) return msg.toString();
		}
		String text = contentText(response);
		if (text != null) return text;
		if (structured != null) return String.valueOf(structured);
		return "(no error detail provided by the server)";
	}

	/**
	 * Extracts the success value from an MCP tool result: structured content
	 * when the server provides it, else the text content blocks (one string,
	 * or a vector of strings for multi-block results) — most external MCP
	 * servers return text-only results, which must not be dropped.
	 */
	static ACell successValue(CallToolResult response) {
		Object structured = response.structuredContent();
		if (structured != null) return RT.cvm(structured);
		List<io.modelcontextprotocol.spec.McpSchema.Content> content = response.content();
		if (content == null || content.isEmpty()) return null;
		AVector<ACell> texts = Vectors.empty();
		for (var block : content) {
			if (block instanceof io.modelcontextprotocol.spec.McpSchema.TextContent tc && tc.text() != null) {
				texts = texts.conj(Strings.create(tc.text()));
			}
		}
		if (texts.count() == 0) return null;
		return (texts.count() == 1) ? texts.get(0) : texts;
	}

	/** Concatenated text content blocks, or null if there are none. */
	private static String contentText(CallToolResult response) {
		List<io.modelcontextprotocol.spec.McpSchema.Content> content = response.content();
		if (content == null) return null;
		StringBuilder sb = new StringBuilder();
		for (var block : content) {
			if (block instanceof io.modelcontextprotocol.spec.McpSchema.TextContent tc && tc.text() != null) {
				if (sb.length() > 0) sb.append('\n');
				sb.append(tc.text());
			}
		}
		return (sb.length() > 0) ? sb.toString() : null;
	}

	/**
	 * Converts an MCP tool's input schema to Convex ACell format.
	 *
	 * <p>As of mcp 2.0 {@code Tool.inputSchema()} is a raw
	 * {@code Map<String,Object>} holding the JSON Schema (earlier releases
	 * exposed a typed {@code JsonSchema} record). We convert it generically,
	 * which faithfully preserves the whole schema (type, properties, required,
	 * {@code $defs}, {@code items}, descriptions, …) rather than copying a
	 * hand-picked subset of fields.</p>
	 *
	 * @param inputSchema The tool's JSON Schema as a raw map (may be null/empty)
	 * @return ACell representing the schema; a minimal object schema if absent
	 */
	private ACell getInputSchema(Map<String, Object> inputSchema) {
		if (inputSchema == null || inputSchema.isEmpty()) {
			return Maps.of(Fields.TYPE, Strings.create("object"));
		}
		try {
			return convertToConvex(inputSchema);
		} catch (Exception e) {
			// If conversion fails, return a basic schema structure
			log.warn("Failed to convert tool input schema to Convex format: " + e.getMessage());
			return Maps.of(
				"type", "object",
				"description", "Input parameters for the tool"
			);
		}
	}
	
	/**
	 * Helper method to convert JsonSchema objects to Convex format
	 * @param obj The Java object to convert
	 * @return ACell representation of the object
	 */
	private ACell convertToConvex(Object obj) {
		if (obj == null) {
			return null;
		} else if (obj instanceof String) {
			return Strings.create((String) obj);
		} else if (obj instanceof Boolean) {
			return RT.cvm((Boolean) obj);
		} else if (obj instanceof Number) {
			return RT.cvm((Number) obj);
		} else if (obj instanceof Map) {
			@SuppressWarnings("unchecked")
			Map<String, Object> map = (Map<String, Object>) obj;
			AMap<AString, ACell> result = Maps.empty();
			for (Map.Entry<String, Object> entry : map.entrySet()) {
				ACell value = convertToConvex(entry.getValue());
				result = result.assoc(Strings.create(entry.getKey()), value);
			}
			return result;
		} else if (obj instanceof List) {
			@SuppressWarnings("unchecked")
			List<Object> list = (List<Object>) obj;
			AVector<ACell> result = Vectors.empty();
			for (Object item : list) {
				ACell value = convertToConvex(item);
				result = result.conj(value);
			}
			return result;
		} else {
			// For other types, convert to string
			return Strings.create(obj.toString());
		}
	}
	
	/**
	 * Lists available MCP tools from the specified server using a persistent session.
	 * @param serverUrl The MCP server URL
	 * @param accessToken Optional access token for authentication
	 * @return ACell containing the list of tools
	 * @throws CoviaException if the server cannot be reached or does not list its tools
	 */
	public ACell listMCPTools(RequestContext ctx, AString serverUrl, String accessToken) {
		List<Tool> tools = listRemoteTools(ctx, serverUrl, accessToken);

		AVector<AMap<AString, ACell>> toolsVector = Vectors.empty();
		for (Tool tool : tools) {
			ACell inputSchema = getInputSchema(tool.inputSchema());
			AMap<AString, ACell> toolMap = Maps.of(
				Fields.NAME, Strings.create(tool.name()),
				Fields.DESCRIPTION, Strings.create(tool.description()),
				Fields.INPUT_SCHEMA, RT.cvm(inputSchema)
			);
			AMap<AString, ACell> annotations = mcpAnnotations(tool);
			if (annotations != null) toolMap = toolMap.assoc(K_ANNOTATIONS, annotations);
			toolsVector = toolsVector.conj(toolMap);
		}

		return Maps.of(
			"tools", toolsVector,
			Fields.TOTAL, AInteger.create(tools.size())
		);
	}

	// ========== Server bridging (#80) ==========

	private static final AString K_AUTH  = Strings.intern("auth");
	private static final AString K_URL   = Strings.intern("url");
	private static final AString K_SCOPE = Strings.intern("scope");
	private static final AString K_ANNOTATIONS = Strings.intern("annotations");
	private static final AString SCOPE_VENUE = Strings.intern("venue");

	/**
	 * Registers an external MCP server and materialises its tools as catalog
	 * operations. Scope {@code user} (default): registry at
	 * {@code w/mcp/servers/<name>}, ops at the caller's
	 * {@code o/mcp/<name>/<tool>}. Scope {@code venue}: registry at
	 * {@code v/mcp/servers/<name>}, ops at {@code v/ops/mcp/<name>/<tool>} —
	 * requires the {@code mcp/manage} ability on {@code v/mcp}.
	 *
	 * <p>The server URL passes the SAME SSRF validation (and operator
	 * allow/block lists) as the http adapter: binding a remote MCP server can
	 * never reach anything a direct HTTP call couldn't. Bridged assets are
	 * self-contained — they work without the registry entry; the registry
	 * exists for refresh/remove bookkeeping.</p>
	 */
	ACell handleAddServer(RequestContext ctx, ACell input) {
		String name = requireServerName(input);
		AString url = RT.ensureString(RT.getIn(input, K_URL));
		if (url == null) throw new InvalidInputException("url is required");
		checkedUrl(url, InvalidInputException::new);
		AString auth = RT.ensureString(RT.getIn(input, K_AUTH));
		boolean venueScope = isVenueScope(ctx, input);

		// SSRF guard — shared with the http adapter, including its allowlist.
		url = Strings.create(engine.outboundUrl(ctx, url.toString()));

		// Discover tools under the REGISTRAR's auth (resolved now, not stored raw)
		String token = resolveAuthRef(ctx, auth, url);
		List<Tool> tools = listRemoteTools(ctx, url, token);

		// Normalise a bare secret ref to the registrar's DID-qualified form so
		// the stored reference has one unambiguous owner (#80 ruling 3).
		AString storedAuth = qualifyAuthRef(auth, ctx);

		RequestContext writeCtx = venueScope ? engine.venueContext() : ctx;
		String opsRoot = opsRoot(venueScope, name);
		AVector<ACell> toolNames = writeBridgedOps(writeCtx, opsRoot, name, url, storedAuth, tools);

		writeLattice(writeCtx, registryPath(venueScope, name), Maps.of(
			K_URL, url,
			K_AUTH, storedAuth,
			Fields.CALLER, ctx.getAuthorityDID(),
			Strings.intern("added"), engine.currentTimestamp(),
			Fields.TOTAL, AInteger.create(toolNames.count())));

		AMap<AString, ACell> result = Maps.of(
			Fields.NAME, Strings.create(name),
			K_SCOPE, venueScope ? SCOPE_VENUE : Strings.intern("user"),
			K_URL, url,
			Strings.intern("tools"), toolNames,
			Fields.TOTAL, AInteger.create(toolNames.count()));
		AString authWarn = rawAuthWarning(auth);
		if (authWarn != null) {
			result = result.assoc(Fields.WARNINGS, Vectors.of(authWarn));
		}
		return result;
	}

	/** Advisory for a literal credential in a server registration — the
	 *  registry persists on the lattice. Secret references (bare or
	 *  DID-qualified) are the supported pattern; null when clean. */
	static AString rawAuthWarning(AString auth) {
		if (auth == null) return null;
		String ref = auth.toString();
		if (ref.startsWith("s/") || ref.startsWith("/s/") || ref.startsWith("did:")) return null;
		return Strings.intern(
			"auth holds a raw credential — the server registry persists on the lattice."
			+ " Store the token with the v/ops/secret/set operation and reference it as"
			+ " s/<name> instead.");
	}

	/**
	 * Curates ONE tool from an MCP server at a caller-chosen catalog path
	 * (#80 — the tool is the entity, the server is just where it lives).
	 * Registry-free: the bridged asset is self-contained, so groups are just
	 * catalog paths — {@code o/research/search_papers} and
	 * {@code o/research/github_search} can point at different servers with
	 * different auth. Paths under the caller's {@code o/} need nothing extra;
	 * {@code v/ops/...} requires the {@code mcp/manage} ability. Removal is
	 * plain {@code covia:delete} on the path — nothing resurrects it.
	 */
	ACell handleAddTool(RequestContext ctx, ACell input) {
		AString url = RT.ensureString(RT.getIn(input, Fields.SERVER));
		if (url == null) throw new InvalidInputException(
			"server is required — the MCP server's base URL, e.g. https://host/mcp");
		checkedUrl(url, InvalidInputException::new);
		AString toolName = RT.ensureString(RT.getIn(input, Fields.TOOL));
		if (toolName == null || !toolName.toString().matches("[A-Za-z0-9_-]{1,128}")) {
			throw new InvalidInputException(
				"tool is required — the remote tool's name exactly as the server lists it"
				+ " (see v/ops/mcp/tools-list)");
		}
		String path = requireToolPath(input);
		boolean venuePath = path.startsWith("v/");
		if (venuePath) requireVenueManage(ctx);

		// SSRF guard — shared with the http adapter, including its allowlist.
		url = Strings.create(engine.outboundUrl(ctx, url.toString()));

		AString auth = RT.ensureString(RT.getIn(input, K_AUTH));
		String token = resolveAuthRef(ctx, auth, url);
		List<Tool> tools = listRemoteTools(ctx, url, token);
		Tool tool = null;
		for (Tool t : tools) {
			if (toolName.toString().equals(t.name())) { tool = t; break; }
		}
		if (tool == null) {
			throw new NotFoundException("Tool '" + toolName + "' not found on MCP server at "
				+ origin(url.toString()) + ". Available tools: " + availableNames(tools), toolName.toString());
		}

		AString storedAuth = qualifyAuthRef(auth, ctx);
		AString nameOverride = RT.ensureString(RT.getIn(input, Fields.NAME));
		AString descOverride = RT.ensureString(RT.getIn(input, Fields.DESCRIPTION));
		AMap<AString, ACell> opMeta = buildBridgedOpMeta(
			"Bridged from MCP server at " + url, url, storedAuth, tool, nameOverride, descOverride);

		// Argument defaults: stored on the op (generic dispatch-time merge —
		// JobManager.applyDefaults); defaulted keys leave the declared
		// schema's required list so callers know they may omit them.
		ACell defsCell = RT.getIn(input, Fields.DEFAULT);
		if (defsCell != null) {
			AMap<AString, ACell> defaults = RT.ensureMap(defsCell);
			if (defaults == null) throw new InvalidInputException(
				"default must be an object of argument values to fill in when the caller omits them");
			if (defaults.count() > 0) opMeta = withDefaults(opMeta, defaults);
		}

		RequestContext writeCtx = venuePath ? engine.venueContext() : ctx;
		writeLattice(writeCtx, path, opMeta);

		AMap<AString, ACell> result = Maps.of(
			Fields.TOOL, Strings.create(tool.name()),
			Fields.PATH, Strings.create(path),
			Fields.SERVER, url);
		AString authWarn = rawAuthWarning(auth);
		if (authWarn != null) {
			result = result.assoc(Fields.WARNINGS, Vectors.of(authWarn));
		}
		return result;
	}

	/** The catalog destination for a curated tool: under the caller's
	 *  {@code o/} or the venue's {@code v/ops/}, naming the op itself. */
	private static String requireToolPath(ACell input) {
		AString p = RT.ensureString(RT.getIn(input, Fields.PATH));
		if (p == null) throw new InvalidInputException(
			"path is required — the catalog location for the bridged tool,"
			+ " e.g. o/research/search_papers (your own operations)"
			+ " or v/ops/... (venue catalog, needs the mcp/manage ability)");
		String path = p.toString();
		boolean ok = (path.startsWith("o/") && path.length() > 2 && !path.endsWith("/"))
			|| (path.startsWith("v/ops/") && path.length() > 6 && !path.endsWith("/"));
		if (!ok) throw new InvalidInputException(
			"path must be under o/ (your operations) or v/ops/ (venue catalog),"
			+ " naming the op itself — e.g. o/research/search_papers. Got: " + path);
		return path;
	}

	/** Tool names for a not-found error — enough for an LLM to self-correct,
	 *  capped so a huge server doesn't flood the message. */
	private static String availableNames(List<Tool> tools) {
		if (tools.isEmpty()) return "(none — the server lists no tools)";
		StringBuilder sb = new StringBuilder();
		int n = 0;
		for (Tool t : tools) {
			if (n >= 40) {
				sb.append(", … (").append(tools.size() - 40)
					.append(" more — list them all with v/ops/mcp/tools-list)");
				break;
			}
			if (n++ > 0) sb.append(", ");
			sb.append(t.name());
		}
		return sb.toString();
	}

	/** Removes a bridged server: deletes its catalog subtree and registry
	 *  entry — nothing else (deletion scope is minimal) — and closes the
	 *  pooled sessions with it. In-flight calls fail at the point of use. */
	ACell handleRemoveServer(RequestContext ctx, ACell input) {
		String name = requireServerName(input);
		boolean venueScope = isVenueScope(ctx, input);
		RequestContext writeCtx = venueScope ? engine.venueContext() : ctx;
		AString url = RT.ensureString(RT.getIn(readLattice(writeCtx, registryPath(venueScope, name)), K_URL));
		deleteLattice(writeCtx, opsRoot(venueScope, name));
		deleteLattice(writeCtx, registryPath(venueScope, name));
		if (url != null) evictServerSessions(url);
		return Maps.of(Fields.NAME, Strings.create(name),
			Strings.intern("removed"), convex.core.data.prim.CVMBool.TRUE);
	}

	/**
	 * Refreshes bridged tools, in one of two modes with deliberately different
	 * semantics:
	 * <ul>
	 *   <li>{@code name} — MIRROR refresh of a registered server: the catalog
	 *       subtree mirrors the server, so reconcile fully — new tools added,
	 *       changed ones rewritten, vanished ones deleted.</li>
	 *   <li>{@code path} — CURATED refresh of hand-picked tools (any catalog
	 *       path, may span servers): schemas and annotations update in place;
	 *       name/description are owner-editable and left untouched; a tool the
	 *       server no longer offers is REPORTED, never deleted — the owner
	 *       picked it, removal is their call via covia:delete.</li>
	 * </ul>
	 */
	ACell handleRefresh(RequestContext ctx, ACell input) {
		AString path = RT.ensureString(RT.getIn(input, Fields.PATH));
		AString nameArg = RT.ensureString(RT.getIn(input, Fields.NAME));
		if (path != null && nameArg != null) throw new InvalidInputException(
			"Provide either name (refresh a mirrored server) or path (refresh curated tools), not both");
		if (path != null) return refreshPath(ctx, path.toString());

		// ---- mirror mode: reconcile a registered server's subtree ----
		String name = requireServerName(input);
		boolean venueScope = isVenueScope(ctx, input);
		RequestContext writeCtx = venueScope ? engine.venueContext() : ctx;

		ACell reg = readLattice(writeCtx, registryPath(venueScope, name));
		AString url = RT.ensureString(RT.getIn(reg, K_URL));
		if (url == null) throw new NotFoundException("Unknown MCP server: " + name
			+ " (no registry entry at " + registryPath(venueScope, name) + ")", name);
		checkedUrl(url, InvalidDefinitionException::new);
		AString auth = RT.ensureString(RT.getIn(reg, K_AUTH));

		evictServerSessions(url); // any that hold a token since replaced
		String token = resolveAuthRef(ctx, auth, url);
		List<Tool> tools = listRemoteTools(ctx, url, token);

		// Reconcile: write the fresh set, delete entries no longer served.
		String opsRoot = opsRoot(venueScope, name);
		java.util.Set<String> fresh = new java.util.HashSet<>();
		for (Tool t : tools) fresh.add(t.name());
		ACell existing = readLattice(writeCtx, opsRoot);
		if (existing instanceof AMap<?, ?> em) {
			for (var entry : ((AMap<AString, ACell>) em).entrySet()) {
				if (!fresh.contains(entry.getKey().toString())) {
					deleteLattice(writeCtx, opsRoot + "/" + entry.getKey());
				}
			}
		}
		AVector<ACell> toolNames = writeBridgedOps(writeCtx, opsRoot, name, url, auth, tools);
		writeLattice(writeCtx, registryPath(venueScope, name),
			RT.ensureMap(reg).assoc(Fields.TOTAL, AInteger.create(toolNames.count())));
		return Maps.of(Fields.NAME, Strings.create(name),
			Strings.intern("tools"), toolNames,
			Fields.TOTAL, AInteger.create(toolNames.count()));
	}

	/**
	 * Curated refresh: walk the bridged ops under a path (one op or a whole
	 * group), re-list each referenced server ONCE, update schemas in place.
	 * A dead server fails its own group and is reported in {@code errors};
	 * other groups still refresh. Fails outright only when nothing could be
	 * refreshed at all.
	 */
	ACell refreshPath(RequestContext ctx, String path) {
		boolean venuePath = path.startsWith("v/");
		if (venuePath) requireVenueManage(ctx);
		RequestContext writeCtx = venuePath ? engine.venueContext() : ctx;

		ACell root = readLattice(writeCtx, path);
		java.util.LinkedHashMap<String, AMap<AString, ACell>> ops = new java.util.LinkedHashMap<>();
		collectBridgedOps(root, path, ops, 0);
		if (ops.isEmpty()) throw new NotFoundException(
			"No bridged MCP tools found at path: " + path
			+ " — bridged ops carry operation.adapter = mcp:tools:call;"
			+ " curate one with v/ops/mcp/add-tool", path);

		// Group by server + auth so each server is listed once
		java.util.LinkedHashMap<String, java.util.List<String>> groups = new java.util.LinkedHashMap<>();
		for (var entry : ops.entrySet()) {
			AMap<AString, ACell> meta = entry.getValue();
			String server = RT.getIn(meta, Fields.OPERATION, Fields.SERVER).toString();
			ACell auth = RT.getIn(meta, Fields.OPERATION, K_AUTH);
			String key = server + "|" + (auth != null ? auth.toString() : "");
			groups.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(entry.getKey());
		}

		long updated = 0, unchanged = 0;
		AVector<ACell> missing = Vectors.empty();
		AVector<ACell> errors = Vectors.empty();
		for (var group : groups.entrySet()) {
			String firstOp = group.getValue().get(0);
			AMap<AString, ACell> firstMeta = ops.get(firstOp);
			AString url = RT.ensureString(RT.getIn(firstMeta, Fields.OPERATION, Fields.SERVER));
			AString auth = RT.ensureString(RT.getIn(firstMeta, Fields.OPERATION, K_AUTH));

			java.util.Map<String, Tool> fresh = new java.util.HashMap<>();
			try {
				String token = resolveAuthRef(ctx, auth, url);
				for (Tool t : listRemoteTools(ctx, url, token)) fresh.put(t.name(), t);
			} catch (CoviaException e) {
				errors = errors.conj(Maps.of(
					Fields.SERVER, url,
					Fields.ERROR, Strings.create(describeFailure(e))));
				continue;
			}

			for (String opPath : group.getValue()) {
				AMap<AString, ACell> meta = ops.get(opPath);
				String remoteName = RT.getIn(meta, Fields.OPERATION, Fields.REMOTE_TOOL_NAME).toString();
				Tool tool = fresh.get(remoteName);
				if (tool == null) {
					log.warn("Curated MCP tool '{}' at {} no longer offered by {}", remoteName, opPath, url);
					missing = missing.conj(Maps.of(
						Fields.PATH, Strings.create(opPath),
						Fields.TOOL, Strings.create(remoteName),
						Fields.SERVER, url));
					continue;
				}
				AMap<AString, ACell> operation = RT.ensureMap(RT.getIn(meta, Fields.OPERATION));
				AMap<AString, ACell> newOp = operation.assoc(Fields.INPUT, getInputSchema(tool.inputSchema()));
				if (tool.outputSchema() != null && !tool.outputSchema().isEmpty()) {
					newOp = newOp.assoc(Fields.OUTPUT, getInputSchema(tool.outputSchema()));
				} else {
					newOp = (AMap<AString, ACell>) newOp.dissoc(Fields.OUTPUT);
				}
				// Argument defaults survive refresh (they live in the operation
				// map) — re-subtract them from the fresh schema's required list.
				AMap<AString, ACell> defs = RT.ensureMap(RT.getIn(newOp, Fields.DEFAULT));
				if (defs != null && defs.count() > 0) {
					newOp = newOp.assoc(Fields.INPUT,
						subtractRequired(RT.getIn(newOp, Fields.INPUT), defs));
				}
				AMap<AString, ACell> newMeta = meta.assoc(Fields.OPERATION, newOp);
				newMeta = withMcpAnnotations(newMeta, tool);
				if (newMeta.equals(meta)) {
					unchanged++;
				} else {
					writeLattice(writeCtx, opPath, newMeta);
					updated++;
				}
			}
		}

		if (updated == 0 && unchanged == 0 && missing.count() == 0) {
			throw new UnavailableException("Could not refresh any bridged tools at " + path
				+ ": " + JSON.print(errors));
		}
		AMap<AString, ACell> result = Maps.of(
			Fields.PATH, Strings.create(path),
			Fields.TOTAL, AInteger.create(ops.size()),
			Strings.intern("updated"), AInteger.create(updated),
			Strings.intern("unchanged"), AInteger.create(unchanged));
		if (missing.count() > 0) result = result.assoc(Strings.intern("missing"), missing);
		if (errors.count() > 0) result = result.assoc(Strings.intern("errors"), errors);
		return result;
	}

	/** Recursively collects bridged ops (operation.adapter = mcp:tools:call
	 *  with a pinned remoteToolName + server) under a catalog value. */
	@SuppressWarnings("unchecked")
	private static void collectBridgedOps(ACell node, String path,
			java.util.Map<String, AMap<AString, ACell>> out, int depth) {
		if (depth > 16 || !(node instanceof AMap<?, ?>)) return;
		AMap<AString, ACell> m = (AMap<AString, ACell>) node;
		ACell adapter = RT.getIn(m, Fields.OPERATION, Fields.ADAPTER);
		if (adapter != null && adapter.toString().startsWith("mcp:tools:call")
				&& RT.getIn(m, Fields.OPERATION, Fields.REMOTE_TOOL_NAME) != null
				&& RT.getIn(m, Fields.OPERATION, Fields.SERVER) != null) {
			out.put(path, m);
			return;
		}
		for (var entry : m.entrySet()) {
			if (!(entry.getKey() instanceof AString key)) continue;
			collectBridgedOps(entry.getValue(), path + "/" + key, out, depth + 1);
		}
	}

	/** Materialises one bridged op per tool; returns the tool names written.
	 *  Tools with path-unsafe names are skipped with a warning log. */
	private AVector<ACell> writeBridgedOps(RequestContext writeCtx, String opsRoot,
			String serverName, AString url, AString auth, List<Tool> tools) {
		AVector<ACell> written = Vectors.empty();
		for (Tool tool : tools) {
			String toolName = tool.name();
			if (toolName == null || !toolName.matches("[A-Za-z0-9_-]{1,128}")) {
				log.warn("Skipping MCP tool with path-unsafe name from '{}': {}", serverName, toolName);
				continue;
			}
			AMap<AString, ACell> opMeta = buildBridgedOpMeta(serverName, url, auth, tool);
			writeLattice(writeCtx, opsRoot + "/" + toolName, opMeta);
			written = written.conj(Strings.create(toolName));
		}
		return written;
	}

	/**
	 * The bridged-op asset metadata (#80) — self-contained: dispatchable with
	 * no registry lookup, hand-authorable without a registry at all. The
	 * op's declared input IS the tool's own schema, so bridged tools are
	 * indistinguishable from native ops to schema validation, agent tool
	 * palettes and the LLM tool conversion. MCP annotations are preserved
	 * verbatim under {@code mcp.annotations} — advisory display data only
	 * (server-asserted hints must never widen a capability decision).
	 */
	AMap<AString, ACell> buildBridgedOpMeta(String serverName, AString url, AString auth, Tool tool) {
		return buildBridgedOpMeta("Bridged from MCP server '" + serverName + "'",
			url, auth, tool, null, null);
	}

	AMap<AString, ACell> buildBridgedOpMeta(String provenance, AString url, AString auth, Tool tool,
			AString nameOverride, AString descOverride) {
		String display = (nameOverride != null) ? nameOverride.toString()
			: (tool.title() != null) ? tool.title()
			: (tool.annotations() != null && tool.annotations().title() != null)
				? tool.annotations().title() : tool.name();
		String baseDesc = (descOverride != null) ? descOverride.toString()
			: (tool.description() != null ? tool.description() : "");
		String desc = baseDesc + "\n\n[" + provenance + "]";

		AMap<AString, ACell> operation = Maps.of(
			Fields.ADAPTER, Strings.intern("mcp:tools:call"),
			Fields.REMOTE_TOOL_NAME, Strings.create(tool.name()),
			Fields.SERVER, url,
			Fields.INPUT, getInputSchema(tool.inputSchema()));
		if (auth != null) operation = operation.assoc(K_AUTH, auth);
		if (tool.outputSchema() != null && !tool.outputSchema().isEmpty()) {
			operation = operation.assoc(Fields.OUTPUT, getInputSchema(tool.outputSchema()));
		}

		AMap<AString, ACell> meta = Maps.of(
			Fields.NAME, Strings.create(display),
			Fields.DESCRIPTION, Strings.create(desc),
			Fields.OPERATION, operation);
		return withMcpAnnotations(meta, tool);
	}

	/** Attaches argument defaults to a bridged op: {@code operation.default}
	 *  (merged under caller input at dispatch — JobManager.applyDefaults) and
	 *  drops defaulted keys from the declared schema's {@code required} list.
	 *  Values may be any type. Purpose-shaping, not policy — callers can
	 *  override; enforcement is a capability gate's job. */
	static AMap<AString, ACell> withDefaults(AMap<AString, ACell> meta, AMap<AString, ACell> defaults) {
		AMap<AString, ACell> operation = RT.ensureMap(RT.getIn(meta, Fields.OPERATION));
		operation = operation.assoc(Fields.DEFAULT, defaults);
		operation = operation.assoc(Fields.INPUT,
			subtractRequired(RT.getIn(operation, Fields.INPUT), defaults));
		return meta.assoc(Fields.OPERATION, operation);
	}

	/** Removes defaulted keys from a JSON schema's {@code required} list —
	 *  the caller may omit them. The properties stay declared (overridable). */
	static ACell subtractRequired(ACell schema, AMap<AString, ACell> defaults) {
		AMap<AString, ACell> s = RT.ensureMap(schema);
		if (s == null) return schema;
		ACell reqCell = s.get(Strings.intern("required"));
		if (!(reqCell instanceof AVector<?> req)) return schema;
		AVector<ACell> remaining = Vectors.empty();
		for (long i = 0; i < req.count(); i++) {
			ACell k = req.get(i);
			if (k instanceof AString ks && defaults.containsKey(ks)) continue;
			remaining = remaining.conj(k);
		}
		if (remaining.count() == req.count()) return schema;
		return (remaining.count() > 0)
			? s.assoc(Strings.intern("required"), remaining)
			: (AMap<AString, ACell>) s.dissoc(Strings.intern("required"));
	}

	/** Attaches the tool's MCP annotations under {@code mcp.annotations}
	 *  (advisory display data only — never widens a capability decision).
	 *  When the tool carries none, the metadata is left untouched — on
	 *  refresh this preserves owner edits rather than stripping them. */
	private static AMap<AString, ACell> withMcpAnnotations(AMap<AString, ACell> meta, Tool tool) {
		AMap<AString, ACell> annotations = mcpAnnotations(tool);
		if (annotations == null) return meta;
		return meta.assoc(Strings.intern("mcp"), Maps.of(K_ANNOTATIONS, annotations));
	}

	/** The annotations a server gives a tool, by their MCP names; null when it gives none. */
	static AMap<AString, ACell> mcpAnnotations(Tool tool) {
		if (tool.annotations() == null) return null;
		AMap<AString, ACell> ann = Maps.empty();
		var a = tool.annotations();
		if (a.title() != null) ann = ann.assoc(Strings.intern("title"), Strings.create(a.title()));
		if (a.readOnlyHint() != null) ann = ann.assoc(Strings.intern("readOnlyHint"), convex.core.data.prim.CVMBool.of(a.readOnlyHint()));
		if (a.destructiveHint() != null) ann = ann.assoc(Strings.intern("destructiveHint"), convex.core.data.prim.CVMBool.of(a.destructiveHint()));
		if (a.idempotentHint() != null) ann = ann.assoc(Strings.intern("idempotentHint"), convex.core.data.prim.CVMBool.of(a.idempotentHint()));
		if (a.openWorldHint() != null) ann = ann.assoc(Strings.intern("openWorldHint"), convex.core.data.prim.CVMBool.of(a.openWorldHint()));
		return (ann.count() == 0) ? null : ann;
	}

	/** Lists a remote server's tools over a pooled session. */
	private List<Tool> listRemoteTools(RequestContext ctx, AString url, String token) {
		return getOrConnect(url.toString(), token).listTools(ctx);
	}

	// ---- scope / path / lattice helpers ----

	private static String requireServerName(ACell input) {
		AString name = RT.ensureString(RT.getIn(input, Fields.NAME));
		if (name == null || !name.toString().matches("[a-z0-9-]{1,64}")) {
			throw new InvalidInputException(
				"Server name is required and must match [a-z0-9-]{1,64}");
		}
		return name.toString();
	}

	/** Venue scope is venue administration (see {@link #requireVenueManage}).
	 *  User scope is the default and needs nothing beyond invoking the op. */
	private boolean isVenueScope(RequestContext ctx, ACell input) {
		boolean venueScope = SCOPE_VENUE.equals(RT.ensureString(RT.getIn(input, K_SCOPE)));
		if (venueScope) requireVenueManage(ctx);
		return venueScope;
	}

	/** Venue-side targets are written as the venue into the shared catalog, so a
	 *  null capability scope is not enough: the caller must be the venue itself
	 *  or present a venue-issued {@code mcp/manage} delegation over
	 *  {@code <venue DID>/v/mcp}. */
	private void requireVenueManage(RequestContext ctx) {
		engine.requireVenueAuthority(ctx, Abilities.V_MCP.toString(), Abilities.MCP_MANAGE);
	}

	private static String opsRoot(boolean venueScope, String name) {
		return (venueScope ? "v/ops/mcp/" : "o/mcp/") + name;
	}

	private static String registryPath(boolean venueScope, String name) {
		return (venueScope ? "v/mcp/servers/" : "w/mcp/servers/") + name;
	}

	/** Bare {@code s/} refs are stored DID-qualified to the registrar, so the
	 *  persisted reference names one unambiguous owner. DID-qualified refs and
	 *  literals pass through unchanged. */
	private static AString qualifyAuthRef(AString auth, RequestContext ctx) {
		if (auth == null) return null;
		String ref = auth.toString();
		if ((ref.startsWith("s/") || ref.startsWith("/s/")) && ctx.getUserDID() != null) {
			// Secrets live in the user's store, so qualify against the user.
			String name = ref.startsWith("/s/") ? ref.substring(3) : ref.substring(2);
			return Strings.create(ctx.getUserDID() + "/s/" + name);
		}
		return auth;
	}

	private void writeLattice(RequestContext ctx, String path, ACell value) {
		engine.jobs().invokeInternal(Strings.create("v/ops/covia/write"),
			Maps.of(Fields.PATH, storedPath(path), Fields.VALUE, value), ctx).join();
	}

	private void deleteLattice(RequestContext ctx, String path) {
		engine.jobs().invokeInternal(Strings.create("v/ops/covia/delete"),
			Maps.of(Fields.PATH, storedPath(path)), ctx).join();
	}

	/**
	 * Where a change to {@code path} is made. {@code v/} is the venue's
	 * read-only view of its {@code w/global}, so a venue entry is changed
	 * there, by the venue.
	 */
	private static AString storedPath(String path) {
		if (!path.startsWith("v/")) return Strings.create(path);
		return Strings.create(CoviaPath.address(CoviaAdapter.venueGlobals(CoviaPath.parse(path))).substring(1));
	}

	private ACell readLattice(RequestContext ctx, String path) {
		try {
			ACell result = engine.jobs().invokeInternal(Strings.create("v/ops/covia/read"),
				Maps.of(Fields.PATH, Strings.create(path)), ctx).join();
			return RT.getIn(result, Fields.VALUE);
		} catch (Exception e) {
			return null;
		}
	}

	// ========== MCP tokens: the MCP access point (ACCESS_TOKENS.md) ==========

	public static final String TOOLS_INVALID = "tools must be an array of operation references, or of objects {operation, name?, description?}";
	public static final String TOOL_NOT_HELD = "tools[%d] names no operation this venue holds: %s";
	public static final String TOOL_NAME_INVALID = "tools[%d] would be named %s, which is not an MCP tool name ([A-Za-z0-9_.-]{1,128}): give it a name";
	public static final String TOOL_NAMES_CLASH = "Two tools would both be named %s: give one of them a name";
	public static final String TOKENS_UNAVAILABLE = "MCP tokens are unavailable: the token adapter is not running";

	/** This access point's name, the key of what an access token keeps for the venue's MCP endpoint. */
	public static final AString ACCESS_POINT = Strings.intern("mcp");

	private static final java.util.regex.Pattern MCP_TOOL_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9_.-]{1,128}");

	/** A token's {@code access.mcp} entry: the tools it offers, checked as {@link #requireTools} checks them. */
	@Override
	public AMap<AString, ACell> tokenEntry(RequestContext ctx, ACell requested) {
		return McpAccess.entry(requireTools(ctx, RT.getIn(requested, Fields.TOOLS)));
	}

	/**
	 * The tool entries a token offers, as an agent's {@code config.tools}: each
	 * a local operation {@code ctx} may read, under an MCP tool name, no two
	 * alike (ToolPalette's naming).
	 */
	private AVector<ACell> requireTools(RequestContext ctx, ACell requested) {
		AVector<ACell> tools = RT.ensureVector(requested);
		if (tools == null) throw new InvalidInputException(TOOLS_INVALID);
		java.util.Set<String> names = new java.util.HashSet<>();
		for (long i = 0; i < tools.count(); i++) {
			ACell entry = tools.get(i);
			AString[] parsed = covia.adapter.agent.ToolPalette.parseConfigToolEntry(entry);
			if (parsed == null) throw new InvalidInputException(TOOLS_INVALID);
			String name = covia.adapter.agent.ToolPalette.localToolName(engine, ctx, entry);
			if (name == null) throw new InvalidInputException(TOOL_NOT_HELD.formatted(i, parsed[0]));
			if (!MCP_TOOL_NAME.matcher(name).matches()) throw new InvalidInputException(TOOL_NAME_INVALID.formatted(i, name));
			if (!names.add(name)) throw new InvalidInputException(TOOL_NAMES_CLASH.formatted(name));
		}
		return tools;
	}

	/** The token adapter, which keeps every access token; MCP tokens are those accepted at MCP alone. */
	private TokenAdapter tokenAdapter() {
		if (engine.getAdapter(TokenAdapter.NAME) instanceof TokenAdapter tokens) return tokens;
		throw new UnavailableException(TOKENS_UNAVAILABLE);
	}

	/** The access an MCP token asks for: the MCP endpoint alone, offering {@code tools}. */
	private static AMap<AString, ACell> mcpAccess(ACell tools) {
		return Maps.of(ACCESS_POINT, Maps.of(Fields.TOOLS, tools));
	}

	/** Whether {@code token} is an MCP token: accepted at MCP alone. */
	private static boolean isMcpToken(AccessToken token) {
		return token.accessPoints().equals(java.util.Set.of(ACCESS_POINT));
	}

	/** What the MCP token operations show of a token, never its bearer. */
	private static AMap<AString, ACell> mcpSummary(AccessToken token) {
		McpAccess access = token.access(ACCESS_POINT, McpAccess::new);
		AMap<AString, ACell> shown = Maps.of(
			Fields.NAME, token.name(),
			Fields.ISSUER, token.issuer(),
			Fields.TOOLS, (access == null) ? Vectors.empty() : access.tools(),
			Fields.CAPS, TokenAdapter.shownCaps(token));
		return TokenAdapter.withTimes(shown, token);
	}

	private static AMap<AString, ACell> mcpResult(TokenAdapter.Issued issued) {
		AMap<AString, ACell> shown = mcpSummary(issued.token());
		return (issued.bearer() == null) ? shown : shown.assoc(Fields.TOKEN, Strings.create(issued.bearer()));
	}

	/** Creates an MCP token offering the input's tools, with {@code mcp/token} on it. */
	ACell handleCreateToken(RequestContext ctx, ACell input) {
		TokenAdapter tokens = tokenAdapter();
		return mcpResult(tokens.create(ctx, TokenAdapter.requireName(input), RT.getIn(input, Fields.ISSUER), mcpAccess(RT.getIn(input, Fields.TOOLS)),
			RT.getIn(input, Fields.CAPS), RT.getIn(input, Fields.EXPIRES), tokens.onlyAt(ACCESS_POINT, Abilities.MCP_TOKEN)));
	}

	/** Changes an MCP token's tools, caps or expiry, or rotates it, with {@code mcp/token} on it. */
	ACell handleUpdateToken(RequestContext ctx, ACell input) {
		TokenAdapter tokens = tokenAdapter();
		ACell tools = RT.getIn(input, Fields.TOOLS);
		return mcpResult(tokens.update(ctx, TokenAdapter.requireName(input), (tools == null) ? null : mcpAccess(tools),
			RT.getIn(input, Fields.CAPS), RT.getIn(input, Fields.EXPIRES),
			convex.core.data.prim.CVMBool.TRUE.equals(RT.getIn(input, Fields.ROTATE)), tokens.onlyAt(ACCESS_POINT, Abilities.MCP_TOKEN)));
	}

	/** Deletes an MCP token, with {@code mcp/token} on it. */
	ACell handleDeleteToken(RequestContext ctx, ACell input) {
		TokenAdapter tokens = tokenAdapter();
		return TokenAdapter.deleted(tokens.delete(ctx, TokenAdapter.requireName(input), tokens.onlyAt(ACCESS_POINT, Abilities.MCP_TOKEN)));
	}

	/** Lists the MCP tokens in the caller's namespace, never their bearers. */
	ACell handleListTokens(RequestContext ctx) {
		return TokenAdapter.listed(tokenAdapter().list(ctx, MCPAdapter::isMcpToken), MCPAdapter::mcpSummary);
	}

	/** An MCP token's bearer again, where the venue keeps it, with {@code admin/token/mcp} on it. */
	ACell handleGetToken(RequestContext ctx, ACell input) {
		TokenAdapter tokens = tokenAdapter();
		AString name = TokenAdapter.requireName(input);
		return Maps.of(Fields.NAME, name, Fields.TOKEN, tokens.bearer(ctx, name, tokens.onlyAt(ACCESS_POINT, Abilities.ADMIN_TOKEN_MCP)));
	}

	/**
	 * Close all persistent client sessions. Should be called during shutdown.
	 */
	public void close() {
		for (McpClientSession session : clientSessions.values()) {
			session.close();
		}
		clientSessions.clear();
	}
	
}
