package covia.adapter;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.a2aproject.sdk.common.A2AHeaders;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.A2AMethods;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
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
import convex.core.exceptions.ParseException;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.remote.ARemoteAgentAdapter;
import covia.adapter.remote.RemoteInteraction;
import covia.adapter.token.TokenAccessPoint;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidDefinitionException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.NotFoundException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.client.HttpClients;
import covia.lattice.Namespace;
import covia.venue.Credentials;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.RemoteJobs;
import covia.venue.api.A2ACodec;

/**
 * Outbound A2A adapter — invoke remote A2A agents as Covia grid operations.
 *
 * <p>Sub-operations:</p>
 * <ul>
 *   <li>{@code a2a:importAgent} — import a standard endpoint or Covia agent as an Asset.</li>
 *   <li>{@code a2a:getAgentCard} — read the imported Agent Card snapshot.</li>
 *   <li>{@code a2a:send} — send a message; one Covia Job mirrors one remote A2A Task,
 *       and a message delivered to the Job continues that Task.</li>
 *   <li>{@code a2a:getTask} / {@code a2a:cancel} — one-shot RPCs against a remote Task.</li>
 *   <li>{@code a2a:raw*} — diagnostic URL/credential-bearing escape hatches.</li>
 * </ul>
 *
 * <p>Uses the SDK's {@link JsonUtil#OBJECT_MAPPER} so polymorphic types
 * (Part, SecurityScheme, etc.) parse correctly. Goes directly via
 * {@link HttpClient} instead of the SDK's {@code Client} — we don't need
 * the card-driven transport configuration here, and going direct keeps
 * error handling explicit.</p>
 */
public class A2AAdapter extends ARemoteAgentAdapter<RemoteInteraction> implements TokenAccessPoint {

	public static final Logger log = LoggerFactory.getLogger(A2AAdapter.class);

	/** This access point's name, the key of what an access token keeps for the venue's A2A endpoints. */
	public static final AString ACCESS_POINT = Strings.intern("a2a");

	public static final String ACCESS_ENTRY_INVALID = "access.a2a must be an empty object";

	/**
	 * A token's {@code access.a2a} entry: an empty object. What the token may
	 * ask and reach over A2A is bounded by its core {@code caps}.
	 */
	@Override
	public AMap<AString, ACell> tokenEntry(RequestContext ctx, ACell requested) {
		AMap<AString, ACell> entry = RT.ensureMap(requested);
		if (entry == null || !entry.isEmpty()) throw new InvalidInputException(ACCESS_ENTRY_INVALID);
		return Maps.empty();
	}

	private static final String AGENT_CARD_PATH = "/.well-known/agent-card.json";
	private static final String A2A_RPC_PATH = "/a2a";
	private static final AString K_AGENT = Strings.intern("agent");
	private static final AString K_AUTH = Strings.intern("auth");
	private static final AString K_CARD = Strings.intern("card");
	private static final AString K_CARD_URL = Strings.intern("cardUrl");
	private static final AString K_ENDPOINT = Strings.intern("endpoint");
	private static final AString K_SECRET = Strings.intern("secret");
	private static final AString K_SCHEME = Strings.intern("scheme");
	/** The instructions in an {@code agent:request}'s input. */
	private static final AString K_TASK = Strings.intern("task");
	private static final AString K_KIND = Strings.intern("kind");
	private static final AString K_TARGET = Strings.intern("target");
	private static final AString K_CONTEXT_ID = Strings.intern("contextId");
	private static final AString K_STATE = Strings.intern("state");
	private static final AString INPUT_REQUIRED_STATE =
		Strings.intern(org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED.name());
	private static final AString K_COVIA_AGENT = Strings.intern("coviaAgent");
	private static final AString K_VENUE = Strings.intern("venue");
	private static final AString K_SUPPORTED_INTERFACES = Strings.intern("supportedInterfaces");
	private static final AString K_PROTOCOL_BINDING = Strings.intern("protocolBinding");
	private static final AString K_PROTOCOL_VERSION = Strings.intern("protocolVersion");
	/** The numeric code of a JSON-RPC error object. */
	private static final AString K_RPC_CODE = Strings.intern("code");
	private static final AString K_SECURITY_SCHEMES = Strings.intern("securitySchemes");
	private static final AString K_API_KEY_SCHEME = Strings.intern("apiKeySecurityScheme");
	private static final AString K_HTTP_AUTH_SCHEME = Strings.intern("httpAuthSecurityScheme");
	private static final AString K_LOCATION = Strings.intern("location");
	/** In a saved authentication: whether its value is a Bearer token. */
	private static final AString K_BEARER = Strings.intern("bearer");
	private static final AString K_AGENT_ASSET = Strings.intern("a2aAgentAsset");
	private static final AString TYPE_A2A_AGENT = Strings.intern("a2a-agent");

	public static Hash IMPORT_AGENT_OPERATION;
	public static Hash GET_AGENT_CARD_OPERATION;
	public static Hash GET_TASK_OPERATION;
	public static Hash CANCEL_OPERATION;
	public static Hash SEND_OPERATION;

	/** Shared by every venue in the process: each client holds a selector thread for its lifetime. */
	private static final HttpClient httpClient = HttpClients.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.build();
	public static final String INVALID_CANCELLATION_RESPONSE = "Invalid remote cancellation response";

	/**
	 * Why a recovered A2A job ended: its caller can no longer use the secret
	 * its bearer came from, and the job keeps no grants, so the venue cannot
	 * send the request again. Formatted with the remote task's ID and the
	 * agent's address, where the caller can follow it.
	 */
	public static final String SECRET_NOT_USABLE =
		"This venue restarted and its caller can no longer use the secret this job signs in with, "
		+ "so it no longer follows remote task %s; follow it at %s";

	/** The remote Task each live mirror Job is bound to, for cancellation and continuation. */
	private record RemoteLink(A2AAdapter adapter, Job job, RequestContext ctx, String rpcUrl, String remoteTaskId,
		RequestAuth auth) implements RemoteInteraction {
		@Override public void deliver(AMap<AString, ACell> message) { adapter.deliver(job, this, message); }
		@Override public void cancel() {
			adapter.engine.remoteJobs().attemptCancellation(job, remoteTaskId,
				() -> adapter.cancelRemote(ctx, rpcUrl, remoteTaskId, auth));
		}
	}

	@Override
	public String getName() {
		return "a2a";
	}

	@Override
	public String getDescription() {
		return "Outbound Agent-to-Agent client. Invoke remote A2A agents as grid operations: "
				+ "fetch agent cards, send messages, get/cancel remote tasks.";
	}

	@Override
	protected void installAssets() {
		// The adapter's own skill: v/skills/a2a lives and dies with this adapter.
		installSkill("grid/a2a", "/skills/a2a.json");
		IMPORT_AGENT_OPERATION   = installAsset("a2a/import-agent", "/adapters/a2a/importAgent.json");
		GET_AGENT_CARD_OPERATION = installAsset("a2a/agent-card", "/adapters/a2a/agentCard.json");
		GET_TASK_OPERATION       = installAsset("a2a/get-task",   "/adapters/a2a/getTask.json");
		CANCEL_OPERATION         = installAsset("a2a/cancel",     "/adapters/a2a/cancel.json");
		SEND_OPERATION           = installAsset("a2a/send",       "/adapters/a2a/send.json");
		// URL/credential-bearing escape hatches for diagnostics and migration.
		// They are deliberately absent from the A2A skill; normal callers import
		// an agent Asset once and use the operations above with {agent: ...}.
		installAsset("a2a/raw/agent-card", "/adapters/a2a/rawAgentCard.json");
		installAsset("a2a/raw/get-task",   "/adapters/a2a/rawGetTask.json");
		installAsset("a2a/raw/cancel",     "/adapters/a2a/rawCancel.json");
		installAsset("a2a/raw/send",       "/adapters/a2a/rawSend.json");
	}

	// ==================== Job-aware dispatch ====================

	/**
	 * Override the job-aware path so {@code a2a:send} can mirror a remote
	 * Task's lifecycle into the local Job. Other sub-ops go through the
	 * default future-based dispatch.
	 */
	@Override
	protected boolean isInteractionOperation(String operation) {
		return "send".equals(operation) || "rawSend".equals(operation);
	}

	@Override public void validateAgent(AMap<AString, ACell> definition) {
		if (RT.ensureString(definition.get(K_ENDPOINT)) == null || RT.ensureMap(definition.get(K_CARD)) == null)
			throw new InvalidInputException(INVALID_AGENT_DEFINITION + "A2A requires endpoint and card");
	}

	@Override public AgentInvocation agentInvocation(String operation, AMap<AString, ACell> definition,
			ACell content, ACell session) {
		if (!"chat".equals(operation) && !"request".equals(operation))
			return super.agentInvocation(operation, definition, content, session);
		AMap<AString, ACell> message = Maps.of("parts", turnParts(content));
		// The context alone, or with the Task whose question this turn answers
		ACell task = RT.getIn(session, Fields.TASK_ID);
		ACell context = (task == null) ? session : RT.getIn(session, K_CONTEXT_ID);
		if (context != null) message = message.assoc(K_CONTEXT_ID, context);
		AMap<AString, ACell> send = Maps.of(K_AGENT, Maps.of(K_AGENT, definition), Fields.MESSAGE, message);
		return new AgentInvocation("send", (task == null) ? send : send.assoc(Fields.TASK_ID, task));
	}

	/**
	 * A turn as message parts: its words as text, which every agent reads, then
	 * the whole of a structured turn as data when it holds more than its words.
	 * An object's words are its {@code task}, the instructions of a request, and
	 * its {@code text}, each a part of its own.
	 */
	private static AVector<ACell> turnParts(ACell content) {
		if (content instanceof AString words) return Vectors.of(textPart(words));
		AVector<ACell> parts = Vectors.empty();
		if (RT.getIn(content, K_TASK) instanceof AString task) parts = parts.conj(textPart(task));
		if (RT.getIn(content, Fields.TEXT) instanceof AString text) parts = parts.conj(textPart(text));
		boolean wordsAlone = !parts.isEmpty() && RT.ensureMap(content).count() == 1;
		return wordsAlone ? parts : parts.conj(Maps.of(Fields.TYPE, "data", "data", content));
	}

	private static AMap<AString, ACell> textPart(AString text) {
		return Maps.of(Fields.TYPE, "text", Fields.TEXT, text);
	}

	/**
	 * The A2A context, with the Task when the turn ended with its question. A
	 * turn that fails or is cancelled keeps the context and lets the Task go,
	 * so one the remote no longer takes answers for fails one turn. One that
	 * never reached the remote changes nothing, so the next answers its question.
	 */
	@Override public ACell agentSession(Job job) {
		if (NOT_SENT_CODE.equals(job.getErrorCode())) return null;
		ACell context = RT.getIn(job.getData(), Fields.OUTPUT, K_CONTEXT_ID);
		if (Status.COMPLETE.equals(job.getStatus()) && asks(job)) return Maps.of(K_CONTEXT_ID, context, Fields.TASK_ID, RT.getIn(job.getData(), Fields.OUTPUT, Fields.ID));
		return (context != null) ? context : RT.getIn(job.getData(), Fields.INPUT, Fields.MESSAGE, K_CONTEXT_ID);
	}

	/** An agent that needs authorisation may go on by itself once it has it, so only a question ends a turn. */
	@Override public boolean asksNextTurn(Job job) {
		return Status.INPUT_REQUIRED.equals(job.getStatus()) && asks(job);
	}

	/** Whether the Task a mirror Job shows waits for input. */
	private static boolean asks(Job job) {
		AString state = RT.ensureString(RT.getIn(job.getData(), Fields.OUTPUT, Fields.STATUS, K_STATE));
		return INPUT_REQUIRED_STATE.equals(state);
	}

	/**
	 * The reply's text or data, as a native agent answers; a reply with neither
	 * is given whole. A Task that waits for input answers with its question.
	 */
	@Override public ACell agentOutput(Job job) {
		if (asks(job)) {
			ACell question = A2ACodec.replyAnswer(RT.getIn(job.getOutput(), Fields.STATUS, Fields.MESSAGE));
			if (question != null) return question;
		}
		ACell answer = A2ACodec.replyAnswer(job.getOutput());
		return (answer != null) ? answer : job.getOutput();
	}

	/** The Message or Task as the remote sent it, with every part of it. */
	@Override public ACell agentReply(Job job) { return job.getOutput(); }

	@Override
	protected void startInteraction(Job job, RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		doSendMirrored(job, ctx, input, "rawSend".equals(getSubOperation(meta)));
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String subOp = getSubOperation(meta);
		if (subOp == null) {
			return CompletableFuture.failedFuture(
					new InvalidDefinitionException("No sub-operation in a2a adapter metadata"));
		}
		return switch (subOp) {
			case "importAgent"  -> importAgent(input, ctx);
			case "getAgentCard" -> fetchAgentCard(input, ctx, false);
			case "getTask"      -> rpcCallWithId(input, ctx, A2AMethods.GET_TASK_METHOD, false);
			case "cancel"       -> rpcCallWithId(input, ctx, A2AMethods.CANCEL_TASK_METHOD, false);
			case "rawAgentCard" -> fetchAgentCard(input, ctx, true);
			case "rawGetTask"   -> rpcCallWithId(input, ctx, A2AMethods.GET_TASK_METHOD, true);
			case "rawCancel"    -> rpcCallWithId(input, ctx, A2AMethods.CANCEL_TASK_METHOD, true);
			case "send", "rawSend" -> {
				// Job-worthy (the #85 delegation pattern, caught live by an agent
				// calling a2a_send as a tool): send exists only in the Job-aware
				// dispatch — the mirror needs a real Job for status propagation,
				// the cancel hook, and the remote task id. Delegate the transient-Job
				// internal path to an owner-attributed Job rather than rejecting.
				Job job = engine.jobs().invokeOperation(meta, input, ctx);
				yield job.future().thenApply(x -> x);
			}
			default -> CompletableFuture.failedFuture(
					new UnsupportedException("Unknown a2a sub-operation: " + subOp));
		};
	}

	// ==================== Imported A2A agent assets ====================

	/**
	 * Resolved transport authentication, with the SecretStore reference its
	 * value was read from, or null for a literal token. Imported assets carry
	 * references; a durable delegation keeps the reference, never the value,
	 * and reads it again after a restart ({@link #saved}).
	 */
	private record RequestAuth(String location, String name, String value, String secret, boolean bearer) {
		static RequestAuth bearer(String token, String secret) {
			return token == null ? null : new RequestAuth("header", "Authorization", "Bearer " + token, secret, true);
		}

		/** Where this authentication goes and the secret it came from: what recovery reads again. */
		AMap<AString, ACell> saved() {
			AMap<AString, ACell> saved = Maps.of(K_LOCATION, Strings.create(location), Fields.NAME, Strings.create(name),
				K_BEARER, convex.core.data.prim.CVMBool.create(bearer));
			return secret == null ? saved : saved.assoc(K_SECRET, Strings.create(secret));
		}

		URI applyTo(URI uri) {
			if (!"query".equals(location)) return uri;
			String encodedName = URLEncoder.encode(name, StandardCharsets.UTF_8);
			String encodedValue = URLEncoder.encode(value, StandardCharsets.UTF_8);
			String raw = uri.toString();
			return URI.create(raw + (uri.getRawQuery() == null ? "?" : "&")
				+ encodedName + "=" + encodedValue);
		}

		void applyHeaders(HttpRequest.Builder builder) {
			if ("header".equals(location)) {
				builder.setHeader(name, value);
			} else if ("cookie".equals(location)) {
				builder.setHeader("Cookie", name + "=" + value);
			}
		}
	}

	/** One resolved immutable agent profile for the lifetime of an invocation. */
	private record AgentTarget(String rpcUrl, AMap<AString, ACell> card,
			RequestAuth auth, Hash assetId) {}

	/**
	 * Import a standard A2A endpoint or a Covia agent endpoint as an immutable
	 * {@code type:a2a-agent} Asset and publish the same snapshot at the caller's
	 * mutable {@code w/a2a/agents/<name>} binding.
	 */
	@SuppressWarnings("unchecked")
	private CompletableFuture<ACell> importAgent(ACell input, RequestContext ctx) {
		AString nameCell = RT.ensureString(RT.getIn(input, Fields.NAME));
		if (nameCell == null || !nameCell.toString().matches("[a-z0-9-]{1,64}")) {
			return CompletableFuture.failedFuture(new InvalidInputException(
				"'name' is required and must match [a-z0-9-]{1,64}"));
		}
		String alias = nameCell.toString();
		String bindingPath = "w/a2a/agents/" + alias;

		AString urlCell = RT.ensureString(RT.getIn(input, Fields.URL));
		AString coviaAgentCell = RT.ensureString(RT.getIn(input, K_COVIA_AGENT));
		if ((urlCell == null) == (coviaAgentCell == null)) {
			return CompletableFuture.failedFuture(new InvalidInputException(
				"Specify exactly one of 'url' or 'coviaAgent'"));
		}

		AMap<AString, ACell> storedAuth;
		try {
			engine.requireAuthority(ctx, Namespace.A, Abilities.ASSET_STORE);
			engine.requireResourceAccess(ctx, Strings.create(bindingPath),
				convex.auth.ucan.Capability.CRUD_WRITE);
			storedAuth = parseStoredAuth(input);
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}

		String cardBase;
		AMap<AString, ACell> targetMeta;
		try {
			if (urlCell != null) {
				cardBase = stripTrailingSlash(urlCell.toString());
				targetMeta = Maps.of(K_KIND, Strings.intern("a2a"), Fields.URL, Strings.create(cardBase));
			} else {
				boolean localReference = coviaAgentCell.toString().startsWith("g/");
				AString venueCell = RT.ensureString(RT.getIn(input, K_VENUE));
				if (venueCell == null && !localReference) throw new InvalidInputException(
					"'venue' is required with a remote coviaAgent address");
				String address = normaliseCoviaAgentAddress(coviaAgentCell.toString(), ctx);
				String venue = stripTrailingSlash(venueCell != null
					? venueCell.toString() : engine.config().getBaseUrl());
				cardBase = venue + "/a2a/" + address;
				targetMeta = Maps.of(
					K_KIND, Strings.intern("covia"),
					K_VENUE, Strings.create(venue),
					K_AGENT, Strings.create(address));
			}
			engine.requireSafeUrl(ctx, normaliseAgentCardUrl(cardBase));
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}

		// A direct bearer binding can authenticate discovery of a private card.
		// Card-named schemes are resolved only after the public card is known.
		RequestAuth discoveryAuth;
		try {
			discoveryAuth = directBearerAuth(storedAuth, ctx, normaliseAgentCardUrl(cardBase));
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}

		return fetchAgentCardUrl(ctx, cardBase, discoveryAuth).thenApply(cardCell -> {
			if (!(cardCell instanceof AMap<?, ?>)) {
				throw new ResponseException("Remote Agent Card is not a JSON object");
			}
			AMap<AString, ACell> card = (AMap<AString, ACell>) cardCell;
			String endpoint = endpointFromCard(card);
			endpoint = engine.outboundUrl(ctx, endpoint);
			requireEndpointFor(normaliseAgentCardUrl(cardBase), endpoint, storedAuth);
			// Validate the stored scheme and secret now, while importing, so a bad
			// binding cannot become a dormant asset that fails only during a task.
			resolveAssetAuth(storedAuth, card, ctx, endpoint);

			AMap<AString, ACell> a2a = Maps.of(
				K_CARD, card,
				K_CARD_URL, Strings.create(normaliseAgentCardUrl(cardBase)),
				K_ENDPOINT, Strings.create(endpoint),
				K_TARGET, targetMeta);
			if (storedAuth != null) a2a = a2a.assoc(K_AUTH, storedAuth);

			AString displayName = RT.ensureString(card.get(Fields.NAME));
			AString description = RT.ensureString(card.get(Fields.DESCRIPTION));
			AMap<AString, ACell> metadata = Maps.of(
				Fields.NAME, displayName != null ? displayName : nameCell,
				Fields.TYPE, TYPE_A2A_AGENT,
				Fields.A2A, a2a,
				K_AGENT, a2a.assoc(Fields.ADAPTER, Strings.create("a2a")));
			if (description != null) metadata = metadata.assoc(Fields.DESCRIPTION, description);

			Hash id = engine.storeUserAsset(JSON.printPretty(metadata), null, ctx);
			engine.jobs().invokeInternal(Strings.create("v/ops/covia/write"), Maps.of(
				Fields.PATH, Strings.create(bindingPath),
				Fields.VALUE, metadata), ctx).join();

			return Maps.of(
				Fields.ID, ctx.getUserDID().append("/a/" + id.toHexString()),
				Fields.PATH, Strings.create(bindingPath),
				K_AGENT_ASSET, Strings.create(id.toHexString()),
				Fields.STORED, convex.core.data.prim.CVMBool.TRUE);
		});
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> parseStoredAuth(ACell input) {
		ACell raw = RT.getIn(input, K_AUTH);
		if (raw == null) return null;
		if (!(raw instanceof AMap<?, ?>)) throw new InvalidInputException("'auth' must be an object");
		AMap<AString, ACell> auth = (AMap<AString, ACell>) raw;
		AString secret = RT.ensureString(auth.get(K_SECRET));
		if (secret == null || !Engine.isSecretRef(secret.toString())) {
			throw new InvalidInputException("auth.secret must be a SecretStore reference such as s/PARTNER_KEY");
		}
		AString kind = RT.ensureString(auth.get(K_KIND));
		AString scheme = RT.ensureString(auth.get(K_SCHEME));
		if ((kind == null) == (scheme == null)) {
			throw new InvalidInputException("auth must specify exactly one of 'kind' or 'scheme'");
		}
		if (kind != null && !"bearer".equalsIgnoreCase(kind.toString())) {
			throw new UnsupportedException("Unsupported direct auth kind '" + kind + "'; supported: bearer");
		}
		ACell named = auth.get(Fields.ORIGIN);
		return (named == null) ? auth : auth.assoc(Fields.ORIGIN, Strings.create(namedOrigin(named)));
	}

	/** The origin of the URL a caller names in {@code auth.origin}, whatever path it has. */
	private static String namedOrigin(ACell named) {
		try {
			return origin(covia.utils.HTTPURLs.normalize(String.valueOf(RT.ensureString(named))).toString());
		} catch (InvalidInputException e) {
			throw new InvalidInputException(INVALID_AUTH_ORIGIN);
		}
	}

	/**
	 * Refuse an import whose endpoint is not one its caller asked for: plain
	 * http when the card came over https, or, when the import has {@code auth},
	 * an origin that is neither the card's nor the one named in
	 * {@code auth.origin}. Takes normalised URLs.
	 */
	static void requireEndpointFor(String cardUrl, String endpoint, AMap<AString, ACell> auth) {
		URI card = URI.create(cardUrl), target = URI.create(endpoint);
		if ("https".equals(card.getScheme()) && !"https".equals(target.getScheme())) {
			throw new InvalidInputException(ENDPOINT_NOT_HTTPS.formatted(remoteName(cardUrl), remoteName(endpoint)));
		}
		if (auth == null || HTTPAdapter.sameOrigin(card, target)) return;
		AString named = RT.ensureString(auth.get(Fields.ORIGIN));
		if (named != null && HTTPAdapter.sameOrigin(URI.create(named.toString()), target)) return;
		throw new InvalidInputException(ENDPOINT_ELSEWHERE.formatted(remoteName(cardUrl), remoteName(endpoint)));
	}

	public static final String INVALID_AUTH_ORIGIN = "auth.origin must be an http or https origin, such as https://agents.example.com";
	/** Takes the origin the card came from, then the endpoint's. */
	public static final String ENDPOINT_NOT_HTTPS =
		"The agent at %s takes calls at %s, which is not https; ask its operator for an https endpoint";
	/** Takes the origin the card came from, then the endpoint's. */
	public static final String ENDPOINT_ELSEWHERE =
		"The agent at %s takes calls at %s; to use auth there, name that origin in auth.origin";

	private static String normaliseCoviaAgentAddress(String value, RequestContext ctx) {
		String address = value;
		if (address.startsWith("g/")) {
			if (ctx.getUserDID() == null) throw new AuthException(
				"A local g/<agentId> reference requires an authenticated user");
			address = ctx.getUserDID() + "/" + address;
		}
		A2ACodec.AgentRef ref = A2ACodec.parseAgentEndpoint("/a2a/" + address);
		if (ref == null) throw new InvalidInputException(
			"coviaAgent must be g/<agentId> or <ownerDID>/g/<agentId>");
		return ref.gridAddress();
	}

	private static String stripTrailingSlash(String value) {
		if (value == null || value.isBlank()) throw new InvalidInputException("URL must not be empty");
		return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
	}

	@SuppressWarnings("unchecked")
	private AgentTarget resolveAgentTarget(ACell input, RequestContext ctx, boolean allowRaw) {
		ACell ref = RT.getIn(input, K_AGENT);
		if (ref == null) {
			if (allowRaw) return resolveRawTarget(input, ctx);
			throw new InvalidInputException("'agent' is required; import one with v/ops/a2a/import-agent");
		}

		ACell value;
		if (ref instanceof AMap<?, ?>) {
			value = ref;
		} else {
			AString path = RT.ensureString(ref);
			if (path == null) throw new InvalidInputException("'agent' must be an asset reference");
			value = engine.resolvePath(path, ctx);
		}
		if (!(value instanceof AMap<?, ?>)) {
			throw new NotFoundException("Cannot resolve A2A agent asset: " + ref, String.valueOf(ref));
		}
		AMap<AString, ACell> metadata = (AMap<AString, ACell>) value;
		AMap<AString, ACell> a2a;
		if (metadata.containsKey(K_AGENT)) {
			a2a = RT.ensureMap(metadata.get(K_AGENT));
			if (a2a == null || !Strings.create("a2a").equals(a2a.get(Fields.ADAPTER)))
				throw new InvalidDefinitionException(INVALID_AGENT_DEFINITION + "expected a2a adapter");
		} else {
			if (!TYPE_A2A_AGENT.equals(RT.ensureString(metadata.get(Fields.TYPE)))) {
				throw new InvalidInputException("Asset is not type 'a2a-agent': " + ref);
			}
			a2a = RT.ensureMap(metadata.get(Fields.A2A));
		}
		if (a2a == null) throw new InvalidDefinitionException("A2A agent asset has no 'a2a' profile");
		AString endpoint = RT.ensureString(a2a.get(K_ENDPOINT));
		AMap<AString, ACell> card = RT.ensureMap(a2a.get(K_CARD));
		if (endpoint == null || card == null) {
			throw new InvalidDefinitionException("A2A agent asset requires a card and endpoint");
		}
		endpoint = Strings.create(engine.outboundUrl(ctx, endpoint.toString()));
		AMap<AString, ACell> authBinding = RT.ensureMap(a2a.get(K_AUTH));
		RequestAuth auth = resolveAssetAuth(authBinding, card, ctx, endpoint.toString());
		return new AgentTarget(endpoint.toString(), card, auth, metadata.getHash());
	}

	private AgentTarget resolveRawTarget(ACell input, RequestContext ctx) {
		AString url = RT.ensureString(RT.getIn(input, Fields.URL));
		if (url == null) throw new InvalidInputException("'agent' is required (or 'url' on a raw A2A operation)");
		String rpcUrl = engine.outboundUrl(ctx, normaliseRpcUrl(url.toString()));
		return new AgentTarget(rpcUrl, null, bearerAuth(input, ctx, rpcUrl), null);
	}

	private RequestAuth directBearerAuth(AMap<AString, ACell> auth, RequestContext ctx, String destination) {
		if (auth == null) return null;
		AString kind = RT.ensureString(auth.get(K_KIND));
		if (kind == null || !"bearer".equalsIgnoreCase(kind.toString())) return null;
		String ref = secretRef(auth);
		return RequestAuth.bearer(resolveSecretRef(ref, ctx, destination), ref);
	}

	@SuppressWarnings("unchecked")
	private RequestAuth resolveAssetAuth(AMap<AString, ACell> auth,
			AMap<AString, ACell> card, RequestContext ctx, String destination) {
		if (auth == null) return null;
		RequestAuth direct = directBearerAuth(auth, ctx, destination);
		if (direct != null) return direct;

		AString schemeName = RT.ensureString(auth.get(K_SCHEME));
		AMap<AString, ACell> schemes = RT.ensureMap(card.get(K_SECURITY_SCHEMES));
		ACell schemeCell = schemes != null ? schemes.get(schemeName) : null;
		if (!(schemeCell instanceof AMap<?, ?>)) {
			throw new InvalidInputException("Agent Card does not declare security scheme '" + schemeName + "'");
		}
		AMap<AString, ACell> scheme = (AMap<AString, ACell>) schemeCell;
		String ref = secretRef(auth);
		String secret = resolveSecretRef(ref, ctx, destination);

		AMap<AString, ACell> apiKey = RT.ensureMap(scheme.get(K_API_KEY_SCHEME));
		if (apiKey != null) {
			AString location = RT.ensureString(apiKey.get(K_LOCATION));
			AString name = RT.ensureString(apiKey.get(Fields.NAME));
			if (location == null || name == null
					|| !("header".equals(location.toString()) || "query".equals(location.toString())
						|| "cookie".equals(location.toString()))) {
				throw new InvalidInputException("API-key scheme '" + schemeName
					+ "' must declare location header, query, or cookie and a name");
			}
			return new RequestAuth(location.toString(), name.toString(), secret, ref, false);
		}

		AMap<AString, ACell> http = RT.ensureMap(scheme.get(K_HTTP_AUTH_SCHEME));
		AString httpScheme = http != null ? RT.ensureString(http.get(K_SCHEME)) : null;
		if (httpScheme != null && "bearer".equalsIgnoreCase(httpScheme.toString())) {
			return RequestAuth.bearer(secret, ref);
		}
		throw new UnsupportedException("Unsupported Agent Card security scheme '" + schemeName
			+ "'; supported: API key and HTTP Bearer");
	}

	/** The SecretStore reference an auth binding names, or null. */
	private static String secretRef(AMap<AString, ACell> auth) {
		AString ref = RT.ensureString(auth.get(K_SECRET));
		return ref == null ? null : ref.toString();
	}

	private String resolveSecretRef(String ref, RequestContext ctx, String destination) {
		String value = ref != null ? engine.resolveSecret(ref, ctx, destination) : null;
		if (value == null) throw new NotFoundException(
			"Cannot resolve A2A auth secret " + Credentials.shown(ref) + " from the caller's SecretStore", String.valueOf(ref));
		return Credentials.sendable(value, ref);
	}

	/**
	 * Where to call the agent: its first JSON-RPC interface for the version of
	 * A2A this adapter speaks, else its first JSON-RPC interface. An interface
	 * that names no protocol counts as one.
	 */
	private static String endpointFromCard(AMap<AString, ACell> card) {
		AVector<?> interfaces = RT.ensureVector(card.get(K_SUPPORTED_INTERFACES));
		if (interfaces != null && !interfaces.isEmpty()) {
			String usable = null;
			TreeSet<String> offered = new TreeSet<>();
			for (long i = 0; i < interfaces.count(); i++) {
				AMap<AString, ACell> entry = RT.ensureMap(interfaces.get(i));
				AString url = (entry == null) ? null : RT.ensureString(entry.get(Fields.URL));
				if (url == null) continue;
				AString binding = RT.ensureString(entry.get(K_PROTOCOL_BINDING));
				if (binding != null && !JSONRPC.equalsIgnoreCase(binding.toString())) {
					offered.add(bindingName(binding.toString()));
					continue;
				}
				AString version = RT.ensureString(entry.get(K_PROTOCOL_VERSION));
				if (version != null && AgentInterface.CURRENT_PROTOCOL_VERSION.equals(version.toString())) return url.toString();
				if (usable == null) usable = url.toString();
			}
			if (usable != null) return usable;
			if (!offered.isEmpty()) throw new UnsupportedException(NO_JSONRPC_INTERFACE.formatted(String.join(", ", offered)));
		}
		// Compatibility with pre-1.0 cards that advertised one top-level URL.
		AString legacy = RT.ensureString(card.get(Fields.URL));
		if (legacy != null) return legacy.toString();
		throw new ResponseException("Agent Card has no supported interface URL");
	}

	/** A binding's name for a message: one A2A defines, since a card's own words are never quoted. */
	private static String bindingName(String binding) {
		for (TransportProtocol known : TransportProtocol.values()) {
			if (known.asString().equalsIgnoreCase(binding)) return known.asString();
		}
		return OTHER_BINDING;
	}

	private static final String JSONRPC = TransportProtocol.JSONRPC.asString();
	/** In {@link #NO_JSONRPC_INTERFACE}: a protocol A2A does not define. */
	public static final String OTHER_BINDING = "another protocol";
	/** The card lists no interface this venue can call. Takes the interfaces it lists. */
	public static final String NO_JSONRPC_INTERFACE =
		"The agent can't be called: it takes %s, and this venue calls A2A agents over JSON-RPC only";

	// ==================== getAgentCard ====================

	private CompletableFuture<ACell> fetchAgentCard(ACell input, RequestContext ctx, boolean allowRaw) {
		if (RT.getIn(input, K_AGENT) != null) {
			try {
				return CompletableFuture.completedFuture(resolveAgentTarget(input, ctx, false).card());
			} catch (RuntimeException e) {
				return CompletableFuture.failedFuture(e);
			}
		}
		if (!allowRaw) return CompletableFuture.failedFuture(new InvalidInputException(
			"'agent' is required; import one with v/ops/a2a/import-agent"));
		AString urlCell = RT.ensureString(RT.getIn(input, Fields.URL));
		if (urlCell == null) {
			return CompletableFuture.failedFuture(new InvalidInputException(
				"'url' is required (remote A2A base or RPC URL)"));
		}
		try {
			String url = engine.outboundUrl(ctx, normaliseAgentCardUrl(urlCell.toString()));
			return fetchAgentCardUrl(ctx, url, bearerAuth(input, ctx, url));
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	private CompletableFuture<ACell> fetchAgentCardUrl(RequestContext ctx, String baseUrl, RequestAuth auth) {
		String url = engine.outboundUrl(ctx, normaliseAgentCardUrl(baseUrl));
		HttpRequest.Builder builder = HttpRequest.newBuilder(authUri(url, auth))
				.GET()
				.header(A2AHeaders.A2A_VERSION, AgentInterface.CURRENT_PROTOCOL_VERSION)
				.timeout(Duration.ofSeconds(30));
		applyAuth(builder, auth);
		HttpRequest req = builder.build();
		engine.requireOutboundHttp(ctx, req.method(), req.uri().toString());
		String at = remoteName(url);
		return reached(httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString()), CARD_UNREACHABLE.formatted(at))
				.thenApply(resp -> {
					int sc = resp.statusCode();
					if (sc < 200 || sc >= 300) {
						throw new ResponseException(CARD_REFUSED.formatted(at, sc), resp);
					}
					return parsed(resp, CARD_NOT_JSON.formatted(at));
				});
	}

	// ==================== What a failed exchange says (ERRORS.md) ====================
	// A remote is named by its origin only, and never quoted. Each takes that origin.

	/** The remote did not answer the request for its Agent Card. */
	public static final String CARD_UNREACHABLE = "Could not reach %s for its Agent Card, or it did not answer in time;"
		+ " check the url and that the agent is running";
	/** Takes the HTTP status too. */
	public static final String CARD_REFUSED = "No Agent Card from %s: it answered HTTP %d; check the url names an A2A agent";
	public static final String CARD_NOT_JSON = "The Agent Card from %s is not valid JSON; check the url names an A2A agent";
	/** No connection was made for a send, so the remote received nothing. */
	public static final String NOT_SENT = "Could not connect to the A2A agent at %s, so it did not receive the message;"
		+ " check that it is running and retry";
	/** The error code of a send that fails with {@link #NOT_SENT}. */
	public static final String NOT_SENT_CODE = "a2a:not-sent";
	/** The remote did not answer a call. */
	public static final String RPC_UNREACHABLE = "Could not reach the A2A agent at %s, or it did not answer in time;"
		+ " check that it is running and retry";
	public static final String RPC_NOT_JSON = "The A2A agent at %s answered with something that is not valid JSON";

	private static String remoteName(String url) {
		String origin = origin(url);
		return (origin != null) ? origin : "(no host)";
	}

	/** {@code exchange}, failing with {@code unreachable} when no answer came back. */
	private static CompletableFuture<HttpResponse<String>> reached(
			CompletableFuture<HttpResponse<String>> exchange, String unreachable) {
		return exchange.exceptionallyCompose(e -> {
			Throwable cause = (e instanceof CompletionException && e.getCause() != null) ? e.getCause() : e;
			return CompletableFuture.failedFuture((cause instanceof IOException)
				? new UnavailableException(unreachable, cause) : cause);
		});
	}

	/** An answer's body as JSON, failing with {@code malformed} when it is not. */
	private static ACell parsed(HttpResponse<String> resp, String malformed) {
		try {
			return JSON.parse(resp.body());
		} catch (ParseException e) {
			ResponseException failure = new ResponseException(malformed, resp);
			failure.initCause(e);
			throw failure;
		}
	}


	private static String normaliseAgentCardUrl(String url) {
		if (url == null || url.isBlank()) {
			throw new InvalidInputException("url must not be empty");
		}
		url = covia.utils.HTTPURLs.normalize(url).toString();
		if (url.endsWith(AGENT_CARD_PATH)) return url;
		// Strip a single trailing slash so we don't double it.
		if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
		return url + AGENT_CARD_PATH;
	}

	// ==================== Generic JSON-RPC call ====================

	/**
	 * Build a params map with an {@code id} field extracted from input. Shared
	 * by {@code getTask} and {@code cancel}, which both take only a task id.
	 */
	private static Map<String, Object> idParams(ACell input) {
		AString id = RT.ensureString(RT.getIn(input, Fields.ID));
		if (id == null) {
			throw new InvalidInputException("'id' is required (remote A2A task ID)");
		}
		Map<String, Object> p = new LinkedHashMap<>();
		p.put("id", id.toString());
		return p;
	}

	/** Keep missing/invalid RPC input on the normal failed-Job path. */
	private CompletableFuture<ACell> rpcCallWithId(ACell input, RequestContext ctx, String method,
			boolean allowRaw) {
		try {
			return rpcCall(input, ctx, method, idParams(input), allowRaw);
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	/**
	 * POST a JSON-RPC 2.0 request to the {@code /a2a} endpoint on the remote
	 * agent and return the {@code result} as a Covia ACell. Throws if the
	 * remote returns an {@code error} — callers get a failed future.
	 */
	private CompletableFuture<ACell> rpcCall(ACell input, RequestContext ctx, String method,
			Map<String, Object> params, boolean allowRaw) {
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("jsonrpc", "2.0");
		envelope.put("id", UUID.randomUUID().toString());
		envelope.put("method", method);
		envelope.put("params", params);

		AgentTarget target;
		try {
			target = resolveAgentTarget(input, ctx, allowRaw);
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
		HttpRequest req = postEnvelope(target.rpcUrl(), envelope, target.auth());

		engine.requireOutboundHttp(ctx, req.method(), req.uri().toString());
		String at = remoteName(target.rpcUrl());
		return reached(httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString()), RPC_UNREACHABLE.formatted(at))
				.thenApply(resp -> {
					int sc = resp.statusCode();
					// Per spec §9, JSON-RPC errors still arrive with HTTP 200;
					// we only reject on non-2xx transport-level failures.
					if (sc < 200 || sc >= 300) {
						throw new ResponseException("A2A RPC failed: HTTP " + sc, resp);
					}
					ACell parsed = parsed(resp, RPC_NOT_JSON.formatted(at));
					if (!(parsed instanceof AMap)) {
						throw new ResponseException("A2A response is not a JSON object", resp);
					}
					@SuppressWarnings("unchecked")
					AMap<AString, ACell> parsedMap = (AMap<AString, ACell>) parsed;
					ACell err = parsedMap.get(Fields.ERROR);
					if (err != null) {
						throw new ResponseException("A2A error: " + conciseDetail(err, 512), resp);
					}
					ACell result = parsedMap.get(Fields.RESULT);
					if (result == null) {
						throw new ResponseException("A2A response has neither result nor error", resp);
					}
					// getTask / cancel both return a Task; unwrap if wrapped.
					return unwrapKind(result, "task");
				});
	}

	static String normaliseRpcUrl(String url) {
		if (url == null || url.isBlank()) {
			throw new InvalidInputException("url must not be empty");
		}
		url = covia.utils.HTTPURLs.normalize(url).toString();
		if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
		// Already an A2A endpoint — the venue front door (…/a2a) or a
		// per-agent endpoint below it (…/a2a/<ownerDID>/g/<agentId>): use it
		// verbatim. Appending /a2a to a per-agent endpoint would corrupt the
		// agent address and 404 at the remote.
		String path;
		try {
			path = URI.create(url).getPath();
		} catch (IllegalArgumentException e) {
			path = null; // not a parseable URI — fall through; the request build fails with the real error
		}
		if (path != null && (path.endsWith(A2A_RPC_PATH) || path.contains(A2A_RPC_PATH + "/"))) return url;
		return url + A2A_RPC_PATH;
	}

	// ==================== a2a:send with mirroring ====================

	@SuppressWarnings("unchecked")
	private void doSendMirrored(Job job, RequestContext ctx, ACell input, boolean allowRaw) {
		engine.remoteJobs().requireNotClosing();
		AgentTarget target;
		try {
			target = resolveAgentTarget(input, ctx, allowRaw);
		} catch (RuntimeException e) {
			job.fail(e);
			return;
		}
		String rpcUrl = target.rpcUrl();
		RequestAuth auth = target.auth();
		if (target.assetId() != null) {
			AString assetId = Strings.create(target.assetId().toHexString());
			job.update(data -> data.assoc(K_AGENT_ASSET, assetId));
		}

		ACell messageRaw = RT.getIn(input, Fields.MESSAGE);
		if (!(messageRaw instanceof AMap)) {
			job.fail("'message' is required and must be an A2A message object"); return;
		}

		AString continuationTaskIdCell = RT.ensureString(RT.getIn(input, Fields.TASK_ID));
		String continuationTaskId = continuationTaskIdCell != null ? continuationTaskIdCell.toString() : null;

		// Build the outbound Message. Roles from local records are not trusted
		// for outbound — we're acting as the user from the remote agent's POV.
		Message parsed = A2ACodec.fromMessageRecord((AMap<AString, ACell>) messageRaw, null, continuationTaskId);
		if (parsed == null) {
			job.fail("Invalid 'message': include at least one supported A2A message part"); return;
		}
		Message outbound = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(parsed.parts())
				.messageId(parsed.messageId() != null ? parsed.messageId() : UUID.randomUUID().toString())
				.contextId(parsed.contextId())
				.taskId(continuationTaskId)
				.build();

		MessageSendParams params = new MessageSendParams(outbound,
			new org.a2aproject.sdk.spec.MessageSendConfiguration(null, null, null, true), null);
		Map<String, Object> envelope = rpcEnvelope(A2AMethods.SEND_MESSAGE_METHOD, params);


		HttpRequest req = postEnvelope(rpcUrl, envelope, auth);
		engine.remoteJobs().prepare(job, "a2a", rpcUrl, auth == null ? Maps.empty() : auth.saved());
		if (job.isFinished()) return;
		engine.requireOutboundHttp(ctx, req.method(), req.uri().toString());
		httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
				.whenComplete((resp, err) -> {
					engine.remoteJobs().received(job, () -> {
					if (err != null) {
						Throwable cause = (err instanceof java.util.concurrent.CompletionException && err.getCause() != null)
								? err.getCause() : err;
						if (McpClientSession.neverConnected(cause)) {
							job.fail(new UnavailableException(NOT_SENT.formatted(remoteName(rpcUrl)), cause).recording(NOT_SENT_CODE, null));
						} else engine.remoteJobs().submissionUnknown(job, cause);
						return;
					}
					try { handleSendResponse(job, ctx, rpcUrl, auth, resp); }
					catch (RuntimeException | Error failure) { engine.remoteJobs().submissionUnknown(job, failure); }
					finally {
						AString id = RemoteJobs.remoteId(job);
						if (id != null && !job.isFinished()) startPoller(job, ctx, rpcUrl, id.toString(), auth);
					}
					});
				});
	}

	private void handleSendResponse(Job job, RequestContext ctx, String rpcUrl, RequestAuth auth, HttpResponse<String> resp) {
		if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
			if (resp.statusCode() >= 500 || resp.statusCode() == 408) {
				engine.remoteJobs().submissionUnknown(job, new UnavailableException("Remote send unavailable"));
				return;
			}
			job.fail("Remote SendMessage failed: HTTP " + resp.statusCode());
			return;
		}
		Map<?, ?> envReply;
		try {
			envReply = JsonUtil.OBJECT_MAPPER.fromJson(resp.body(), Map.class);
		} catch (Exception e) {
			engine.remoteJobs().submissionUnknown(job, e);
			return;
		}
		Object error = envReply.get("error");
		if (error != null) {
			job.fail("Remote SendMessage error: " + conciseDetail(error, 512));
			return;
		}
		Object result = envReply.get("result");
		if (result == null) {
			engine.remoteJobs().submissionUnknown(job, new ResponseException("Missing remote result"));
			return;
		}

		// SendMessageResponse is a union {task: Task} | {message: Message}
		// (spec §3.2.3); venues before 0.13 answer with the Task itself. Either
		// way the Covia Job output is the flat Task map.
		Task remoteTask;
		ACell taskCell;
		try {
			String resultJson = JsonUtil.OBJECT_MAPPER.toJson(result);
			AMap<AString, ACell> resultMap = RT.ensureMap(JSON.parse(resultJson));
			if (resultMap != null && resultMap.get(Strings.intern("message")) != null) {
				job.completeWith(resultMap.get(Strings.intern("message")), data -> RemoteJobs.observed(data, Status.COMPLETE));
				return;
			}
			taskCell = unwrapKind(JSON.parse(resultJson), "task");
			remoteTask = JsonUtil.OBJECT_MAPPER.fromJson(JSON.print(taskCell).toString(), Task.class);
		} catch (Exception e) {
			engine.remoteJobs().submissionUnknown(job, e);
			return;
		}
		ACell rawResultCell = taskCell; // renamed, same semantics below

		String remoteTaskId = remoteTask.id();
		engine.remoteJobs().accepted(job, remoteTaskId, () -> bind(job, ctx, rpcUrl, remoteTaskId, auth));

		if (remoteTask.status().state().isFinal()) {
			finishJobWithRemoteTask(job, remoteTask, rawResultCell);
			return;
		}
		if (remoteTask.status().state().isInterrupted()) {
			applyInterruptedState(job, remoteTask, rawResultCell);
		} else {
			showProgress(job, remoteTask);
		}
	}

	/**
	 * Reconstructible observation with bounded requests and no task lifetime deadline.
	 */
	private void startPoller(Job job, RequestContext ctx, String rpcUrl, String remoteTaskId, RequestAuth auth) {
		engine.remoteJobs().observe(job, () -> {
			try { return CompletableFuture.completedFuture(RT.ensureMap(pollRemote(ctx, rpcUrl, remoteTaskId, auth).rawResultCell())); }
			catch (Exception e) { return CompletableFuture.failedFuture(e); }
		}, snapshot -> {
			Task task = JsonUtil.OBJECT_MAPPER.fromJson(JSON.print(snapshot).toString(), Task.class);
			if (!remoteTaskId.equals(task.id())) throw new ResponseException("Remote task ID mismatch");
			if (task.status().state().isFinal()) finishJobWithRemoteTask(job, task, snapshot);
			else applyInterruptedState(job, task, snapshot);
		});
	}

	/**
	 * Bind a mirror Job to its accepted remote Task: local cancellation reaches
	 * the Task, and a message delivered to the Job continues it.
	 */
	private void bind(Job job, RequestContext ctx, String rpcUrl, String remoteTaskId, RequestAuth auth) {
		bindInteraction(job, new RemoteLink(this, job, ctx, rpcUrl, remoteTaskId, auth));
	}

	// ==================== continuation of a mirrored Task ====================

	/**
	 * Relay input delivered to a mirror Job to its remote Task (#507). An
	 * interrupted remote Task is waiting on the caller, so the caller's reply to
	 * the local Job is a continuation {@code SendMessage} on that Task.
	 *
	 * <p>Synchronous: returning normally means the remote agent accepted the
	 * message and the Job already reflects its response. A rejection or an
	 * unacknowledged send changes nothing locally and is thrown to the
	 * deliverer, so a reply is never silently dropped.</p>
	 */
	private void deliver(Job job, RemoteLink link, AMap<AString, ACell> messageRecord) {
		RequestContext ctx = link.ctx();
		engine.remoteJobs().requireNotClosing();
		MessageSendParams params = new MessageSendParams(
			continuation(job, link, messageRecord.get(Fields.MESSAGE)),
			new org.a2aproject.sdk.spec.MessageSendConfiguration(null, null, null, true), null);
		HttpRequest req = postEnvelope(link.rpcUrl(),
			rpcEnvelope(A2AMethods.SEND_MESSAGE_METHOD, params), link.auth());

		engine.requireOutboundHttp(ctx, req.method(), req.uri().toString());
		HttpResponse<String> resp;
		try {
			resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw unacknowledged(e);
		} catch (IOException | RuntimeException e) {
			throw unacknowledged(e);
		}
		AMap<AString, ACell> snapshot = continuationSnapshot(resp);
		if (snapshot == null) return;
		Task task;
		try {
			task = JsonUtil.OBJECT_MAPPER.fromJson(JSON.print(snapshot).toString(), Task.class);
		} catch (Exception e) {
			throw unacknowledged(e);
		}
		if (!link.remoteTaskId().equals(task.id())) {
			throw new ResponseException("Remote agent answered for a different task");
		}
		// Same fence as the initial send: apply the response and re-arm the
		// observer under the Job lock, so a poll answered before the remote saw
		// this message cannot regress the newer state.
		engine.remoteJobs().received(job, () -> {
			if (task.status().state().isFinal()) finishJobWithRemoteTask(job, task, snapshot);
			else applyInterruptedState(job, task, snapshot);
			if (!job.isFinished()) startPoller(job, ctx, link.rpcUrl(), link.remoteTaskId(), link.auth());
		});
	}

	/**
	 * The outbound continuation. A delivered {@code {role, parts}} record is
	 * sent as it is; any other body — REST delivery wraps a bare value as
	 * {@code {content}} — travels as a single text or data part.
	 */
	@SuppressWarnings("unchecked")
	private static Message continuation(Job job, RemoteLink link, ACell message) {
		Message parsed = message instanceof AMap
			? A2ACodec.fromMessageRecord((AMap<AString, ACell>) message, null, link.remoteTaskId()) : null;
		ACell content = RT.getIn(message, Fields.CONTENT);
		AString contextId = RT.ensureString(RT.getIn(job.getData(), Fields.OUTPUT, "contextId"));
		return Message.builder()
			.role(Message.Role.ROLE_USER)
			.parts(parsed != null ? parsed.parts()
				: java.util.List.of(A2ACodec.toPart(content != null ? content : message)))
			.messageId(parsed != null ? parsed.messageId() : UUID.randomUUID().toString())
			.contextId(contextId == null ? null : contextId.toString())
			.taskId(link.remoteTaskId())
			.build();
	}

	/**
	 * The remote Task snapshot after a continuation, or null when the agent
	 * answered with a bare Message: the Task's own state stays with the observer.
	 * A 4xx or a JSON-RPC error is a definite refusal; anything else that is not
	 * a result leaves delivery unknown.
	 */
	private static AMap<AString, ACell> continuationSnapshot(HttpResponse<String> resp) {
		int code = resp.statusCode();
		if (code >= 500 || code == 408) throw unacknowledged(null);
		if (code < 200 || code >= 300) {
			throw new InvalidStateException("Remote agent rejected the message: HTTP " + code);
		}
		AMap<AString, ACell> reply;
		try {
			reply = RT.ensureMap(JSON.parse(resp.body()));
		} catch (Exception e) {
			throw unacknowledged(e);
		}
		ACell error = reply == null ? null : reply.get(Fields.ERROR);
		if (error != null) {
			throw new InvalidStateException("Remote agent rejected the message: "
				+ conciseDetail(JSON.print(error), 512));
		}
		AMap<AString, ACell> result = reply == null ? null : RT.ensureMap(reply.get(Fields.RESULT));
		if (result == null) throw unacknowledged(null);
		if (result.get(Fields.MESSAGE) != null) return null;
		AMap<AString, ACell> snapshot = RT.ensureMap(unwrapKind(result, "task"));
		if (snapshot == null) throw unacknowledged(null);
		return snapshot;
	}

	/** Delivery is unknown, not refused. Exception text may carry a credential-bearing URL. */
	private static ResponseException unacknowledged(Throwable cause) {
		return new ResponseException("Remote agent did not acknowledge the message"
			+ (cause == null ? "" : ": " + cause.getClass().getSimpleName()));
	}

	@Override public void recoverJob(Job job) {
		AMap<AString, ACell> kept = engine.remoteJobs().kept(job);
		if (kept == null) { super.recoverJob(job); return; }
		AString id = RemoteJobs.remoteId(job);
		if (id == null) { engine.remoteJobs().submissionUnknown(job, null); return; }
		try {
			String target = RT.ensureString(kept.get(RemoteJobs.TARGET)).toString();
			AMap<AString, ACell> saved = engine.remoteJobs().connection(job);
			// A literal token only the request presented; it was not kept
			if (saved.get(K_LOCATION) != null && secretRef(saved) == null) {
				engine.remoteJobs().credentialNotKept(job);
				return;
			}
			RequestAuth auth;
			try {
				auth = restoreAuth(job, saved, target);
			} catch (AuthException | NotFoundException unusable) {
				// A secret the job's caller cannot use now ends it
				engine.remoteJobs().end(job, SECRET_NOT_USABLE.formatted(id, target));
				return;
			}
			RequestContext ctx = engine.jobs().callerContext(job);
			bind(job, ctx, target, id.toString(), auth);
			startPoller(job, ctx, target, id.toString(), auth);
		} catch (RuntimeException e) { engine.remoteJobs().unavailable(job, e); }
	}

	/**
	 * Reads a saved authentication's secret again, under the authority the
	 * job's caller holds now, in the state its job keeps
	 * ({@link covia.venue.JobManager#callerContext}), presenting again the
	 * grants its request presented: a rotated secret is sent as it now stands,
	 * and one the caller can no longer use is refused.
	 *
	 * @throws AuthException when the caller cannot act now, or cannot use the secret without a grant
	 * @throws NotFoundException when the secret no longer exists
	 */
	private RequestAuth restoreAuth(Job job, AMap<AString, ACell> saved, String destination) {
		AString location = RT.ensureString(saved.get(K_LOCATION));
		if (location == null) return null;
		String ref = secretRef(saved);
		String value = resolveSecretRef(ref, engine.jobs().callerContext(job), destination);
		if (convex.core.data.prim.CVMBool.TRUE.equals(saved.get(K_BEARER))) return RequestAuth.bearer(value, ref);
		return new RequestAuth(location.toString(), RT.ensureString(saved.get(Fields.NAME)).toString(), value, ref, false);
	}

	@Override public void suspendJob(Job job) {
		if (engine.remoteJobs().kept(job) != null) engine.remoteJobs().suspend(job);
		else super.suspendJob(job);
	}
	/**
	 * Unwrap a StreamingEventKind discriminator ({@code {"task": {...}}} or
	 * {@code {"message": {...}}}) to the inner map. Returns the cell unchanged
	 * if it's not wrapped: {@code GetTask} and {@code CancelTask} answer with the
	 * Task itself, as venues before 0.13 do to {@code SendMessage} too.
	 */
	@SuppressWarnings("unchecked")
	private static ACell unwrapKind(ACell cell, String kind) {
		if (cell instanceof AMap) {
			AMap<AString, ACell> map = (AMap<AString, ACell>) cell;
			ACell inner = map.get(Strings.create(kind));
			if (inner != null) return inner;
		}
		return cell;
	}

	/** Remote state + the raw result cell preserving the remote's exact JSON. */
	private record PollResult(Task task, ACell rawResultCell) {}

	private PollResult pollRemote(RequestContext ctx, String rpcUrl, String remoteTaskId, RequestAuth auth) throws Exception {
		Map<String, Object> params = Map.of("id", remoteTaskId);
		Map<String, Object> envelope = rpcEnvelope(A2AMethods.GET_TASK_METHOD, params);
		HttpRequest req = postEnvelope(rpcUrl, envelope, auth);
		engine.requireOutboundHttp(ctx, req.method(), req.uri().toString());
		HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
		if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
			throw new ResponseException("Remote getTask failed: HTTP " + resp.statusCode(), resp);
		}
		@SuppressWarnings("rawtypes")
		Map envReply = JsonUtil.OBJECT_MAPPER.fromJson(resp.body(), Map.class);
		Object error = envReply.get("error");
		if (error != null) throw new ResponseException("Remote getTask error: " + conciseDetail(error, 512), resp);
		Object result = envReply.get("result");
		if (result == null) throw new ResponseException("Remote getTask response has neither result nor error", resp);
		String resultJson = JsonUtil.OBJECT_MAPPER.toJson(result);
		ACell raw = unwrapKind(JSON.parse(resultJson), "task");
		Task task = JsonUtil.OBJECT_MAPPER.fromJson(JSON.print(raw).toString(), Task.class);
		return new PollResult(task, raw);
	}

	/** A remote task that ended without completing, by its state; the remote's own reason follows when it gives one. */
	public static final String REMOTE_TASK = "Remote task %s";

	private void finishJobWithRemoteTask(Job job, Task remote, ACell rawTaskCell) {
		AString coviaStatus = A2ACodec.fromTaskState(remote.status().state());
		if (remote.status().state() == org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED) {
			job.completeWith(rawTaskCell, data -> RemoteJobs.observed(data, coviaStatus));
		} else {
			// Failed / cancelled / rejected — terminal non-success. Surface the
			// remote state on the local Job with the task as output, and the
			// reason the remote gives, if it gives one.
			String reason = Job.progressMessage(A2ACodec.progressOf(remote.status().message()));
			String error = REMOTE_TASK.formatted(coviaStatus) + ((reason == null) ? "" : ": " + reason);
			job.update(current -> RemoteJobs.observed(current, coviaStatus)
					.assoc(Fields.STATUS, coviaStatus)
					.assoc(Fields.ERROR, Strings.create(error))
					.assoc(Fields.OUTPUT, rawTaskCell));
		}
	}

	private void applyInterruptedState(Job job, Task remote, ACell rawTaskCell) {
		AString coviaStatus = A2ACodec.fromTaskState(remote.status().state());
		AString localStatus = Status.PENDING.equals(coviaStatus) ? Status.STARTED : coviaStatus;
		job.update(current -> {
			AMap<AString, ACell> next = RemoteJobs.observed(current, coviaStatus)
				.assoc(Fields.STATUS, localStatus).assoc(Fields.OUTPUT, rawTaskCell);
			return next.equals(current) ? null : next;
		});
		showProgress(job, remote);
	}

	/**
	 * The status message of a remote Task that works, or waits for the caller,
	 * is its progress, so whoever follows the Job sees what is asked: recorded on
	 * the mirror as any Job's is, replacing the last, and cleared otherwise.
	 */
	private static void showProgress(Job job, Task remote) {
		var state = remote.status().state();
		boolean says = state == org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING || state.isInterrupted();
		job.setProgress(says ? A2ACodec.progressOf(remote.status().message()) : null);
	}

	private AMap<AString, ACell> cancelRemote(RequestContext ctx, String rpcUrl, String remoteTaskId, RequestAuth auth) throws Exception {
		Map<String, Object> envelope = rpcEnvelope(A2AMethods.CANCEL_TASK_METHOD, Map.of("id", remoteTaskId));
		HttpRequest req = postEnvelope(rpcUrl, envelope, auth);
		engine.requireOutboundHttp(ctx, req.method(), req.uri().toString());
		HttpResponse<String> response = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			return RemoteJobs.cancellationHttpFailure(response.statusCode());
		}
		AMap<AString, ACell> reply = RT.ensureMap(JSON.parse(response.body()));
		AMap<AString, ACell> error = RT.ensureMap(reply.get(Fields.ERROR));
		if (error != null) {
			// Error text/data may contain secrets; retain only the protocol code.
			ACell code = error.get(K_RPC_CODE);
			if (!(code instanceof convex.core.data.prim.CVMLong)) throw new ResponseException(INVALID_CANCELLATION_RESPONSE);
			return Maps.of(RemoteJobs.OUTCOME, RemoteJobs.OUTCOME_REJECTED, Fields.ERROR_CODE, code);
		}
		ACell raw = unwrapKind(reply.get(Fields.RESULT), "task");
		Task task = JsonUtil.OBJECT_MAPPER.fromJson(JSON.print(raw).toString(), Task.class);
		if (!remoteTaskId.equals(task.id())) throw new ResponseException(INVALID_CANCELLATION_RESPONSE);
		if (task.status() == null || task.status().state() == null
				|| task.status().state() == org.a2aproject.sdk.spec.TaskState.TASK_STATE_UNSPECIFIED) {
			throw new ResponseException(INVALID_CANCELLATION_RESPONSE);
		}
		return RemoteJobs.cancellationResult(A2ACodec.fromTaskState(task.status().state()));
	}

	// ==================== envelope + HTTP helpers ====================

	private static Map<String, Object> rpcEnvelope(String method, Object params) {
		Map<String, Object> env = new LinkedHashMap<>();
		env.put("jsonrpc", "2.0");
		env.put("id", UUID.randomUUID().toString());
		env.put("method", method);
		env.put("params", params);
		return env;
	}

	static HttpRequest postEnvelope(String rpcUrl, Map<String, Object> envelope, String bearer) {
		return postEnvelope(rpcUrl, envelope, RequestAuth.bearer(bearer, null));
	}

	private static HttpRequest postEnvelope(String rpcUrl, Map<String, Object> envelope, RequestAuth auth) {
		String body = JsonUtil.OBJECT_MAPPER.toJson(envelope);
		HttpRequest.Builder builder = HttpRequest.newBuilder(authUri(rpcUrl, auth))
				.header("Content-Type", "application/json")
				.header(A2AHeaders.A2A_VERSION, AgentInterface.CURRENT_PROTOCOL_VERSION)
				.header("Accept", "application/a2a+json, application/json")
				.timeout(Duration.ofSeconds(30))
				.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
		applyAuth(builder, auth);
		return builder.build();
	}

	private static URI authUri(String url, RequestAuth auth) {
		URI uri = URI.create(url);
		return auth == null ? uri : auth.applyTo(uri);
	}

	private static void applyAuth(HttpRequest.Builder builder, RequestAuth auth) {
		if (auth != null) auth.applyHeaders(builder);
	}

	/**
	 * Resolve standard HTTP Bearer authentication for one outbound A2A
	 * invocation. A secret reference is resolved in the caller's SecretStore;
	 * a literal token is accepted for one-off interoperability. These inputs are
	 * transport credentials only — they are never added to the A2A payload.
	 */
	String resolveBearer(ACell input, RequestContext ctx, String destination) {
		AString secret = Credentials.input(input, Fields.BEARER_SECRET);
		AString literal = Credentials.input(input, Fields.BEARER_TOKEN);
		if (secret != null && literal != null) {
			throw new InvalidInputException("Specify only one of 'bearerSecret' or 'bearerToken'");
		}
		if (literal != null) {
			String token = literal.toString();
			if (token.isBlank()) throw new InvalidInputException("'bearerToken' must not be empty");
			return Credentials.sendable(token, null);
		}
		if (secret == null) return null;
		String ref = secret.toString();
		if (ref.isBlank()) throw new InvalidInputException("'bearerSecret' must not be empty");
		String token = engine.resolveSecret(ref, ctx, destination);
		if (token == null) {
			throw new NotFoundException("Cannot resolve bearerSecret " + Credentials.shown(ref)
				+ "; store it with secret:set or pass an existing s/<name> reference", ref);
		}
		return Credentials.sendable(token, ref);
	}

	/** {@link #resolveBearer} as a request's authentication, keeping the reference a secret was read from. */
	private RequestAuth bearerAuth(ACell input, RequestContext ctx, String destination) {
		AString secret = Credentials.input(input, Fields.BEARER_SECRET);
		return RequestAuth.bearer(resolveBearer(input, ctx, destination), secret == null ? null : secret.toString());
	}

	@SuppressWarnings("unused")
	private static final Class<?>[] _keepTypes = {JsonUtil.class};
}
