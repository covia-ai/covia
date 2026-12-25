package covia.adapter.websocket;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import convex.auth.ucan.Capability;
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
import convex.core.util.JSON;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import covia.adapter.AAdapter;
import covia.adapter.AgentAdapter;
import covia.adapter.OutboundCredentials;
import covia.adapter.PassedInput;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Principals;
import covia.utils.NearestNames;
import covia.venue.AdapterState;
import covia.venue.Agent;
import covia.venue.Engine;
import covia.venue.Ids;
import covia.venue.RequestContext;
import covia.venue.RouteText;
import covia.venue.Session;
import covia.venue.socket.SocketSettings;
import covia.venue.socket.SocketTarget;

/**
 * WebSockets a principal keeps open to other servers (docs/adapters/WEBSOCKET.md).
 * An agent or a user opens one by name, sends on it, and reads what arrives;
 * each message can also go to the agent session that opened it, or run an
 * operation. A socket is a record in this adapter's state, at
 * {@code users/<did>/<name>}, holding references to credentials and never
 * their values. While the adapter runs it keeps one connection open for each
 * record, acting as the principal that opened it, with the authority that
 * principal has at the time.
 */
public class WebSocketAdapter extends AAdapter implements AutoCloseable {

	public static final String NAME = "websocket";
	/** The most sockets one user and its agents may keep, when none is configured. */
	public static final long DEFAULT_MAX_PER_USER = 20;

	private static final AString ADAPTER = Strings.intern(NAME);

	static final AString K_STATE = Strings.intern("state");
	static final AString K_LAST = Strings.intern("last");
	static final AString K_MORE = Strings.intern("more");
	static final AString K_MISSED = Strings.intern("missed");
	static final AString K_TIME = Strings.intern("time");
	private static final AString K_AFTER = Strings.intern("after");
	private static final AString K_PROTOCOLS = Strings.intern("protocols");
	private static final AString K_NOTIFY = Strings.intern("notify");
	private static final AString K_SOCKET = Strings.intern("socket");
	private static final AString K_SOCKETS = Strings.intern("sockets");
	private static final AString K_USERS = Strings.intern("users");
	private static final AString K_CLOSED = Strings.intern("closed");
	private static final AString K_TRUNCATED = Strings.intern("truncated");
	static final AString K_MAX_PER_USER = Strings.intern("maxPerUser");

	/** How long {@code connect} waits to say how the first connection went. */
	private static final long CONNECT_WAIT_MILLIS = 15_000;
	private static final long MAX_WAIT_MILLIS = 120_000;
	private static final long DEFAULT_LIMIT = 20;
	/** A session with this many messages waiting takes no more from a socket until its agent has read some. */
	static final long MAX_SESSION_WAITING = 50;
	/** The most characters of one message an agent session is sent; the whole of it can be read. */
	static final int MAX_SESSION_TEXT = 16_000;

	private static final Pattern SOCKET_NAME = Pattern.compile("[a-z0-9-]{1,64}");
	private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]+");
	/** Headers that carry credentials, which a socket keeps only as references. */
	private static final Set<String> CREDENTIAL_HEADERS = Set.of("authorization", "cookie", "proxy-authorization");

	public static final String AUTHENTICATION_REQUIRED = "WebSockets belong to an authenticated user";
	public static final String NAME_INVALID = "name is required and must match [a-z0-9-]{1,64}, other than 'g'";
	public static final String URL_REQUIRED = "url is required: the wss address to connect to";
	public static final String MESSAGE_REQUIRED = "message is required: text, or a JSON value to send as text";
	public static final String SOCKET_EXISTS = "A WebSocket named %s already exists: close it first, or choose another name";
	public static final String SOCKET_NOT_FOUND = "No WebSocket named %s";
	public static final String TOO_MANY = "This account already keeps %d WebSockets, the most allowed: close one first";
	public static final String NOT_RUNNING = "The websocket adapter is not running";
	public static final String BAD_FIELD = "%s must be %s";
	public static final String BAD_HEADER = "'%s' is not a header name";
	public static final String CREDENTIAL_HEADER = "Header %s carries a credential: name a stored secret in bearerSecret or secretHeaders";
	public static final String TWO_HEADERS = "Header %s is given twice";
	public static final String NOTIFY_NEEDS_SESSION = "notify needs an agent session: only an agent can ask for messages in its conversation";
	public static final String NOTIFY_OR_OPERATION = "Give either notify or operation, not both";
	public static final String SESSION_BUSY = "The session that opened the WebSocket has %d messages waiting, so this one was not added: it can still be read with receive";
	public static final String SESSION_GONE = "The session that opened the WebSocket no longer takes messages: they can still be read with receive";
	/** A setting not known here: the setting, then {@link NearestNames#hint}. */
	public static final String UNKNOWN_SETTING = "adapters.websocket: unknown setting '%s'%s";
	public static final String BAD_LIMIT = "adapters.websocket.maxPerUser must be a positive integer, got: %s";

	private record Key(AString owner, AString name) {}

	private final Map<Key, AgentSocket> live = new ConcurrentHashMap<>();
	private final SocketSettings settings;
	private volatile long maxPerUser = DEFAULT_MAX_PER_USER;
	/** Guarded by this, as starting and stopping live sockets is. */
	private boolean running;

	public WebSocketAdapter() { this(SocketSettings.DEFAULT); }

	/** @param settings how every socket is kept */
	WebSocketAdapter(SocketSettings settings) { this.settings = settings; }

	@Override
	public String getName() { return NAME; }

	@Override
	public String getDescription() {
		return "Keeps WebSockets open to other servers for users and agents: connect, send, receive, list and close. "
			+ "Messages can be read when wanted, arrive in the agent session that opened the socket, or run an operation each.";
	}

	@Override
	protected void installAssets() {
		installSkill("ops-tools/websockets", "/skills/websockets.json");
		for (String op : List.of("connect", "send", "receive", "list", "close")) {
			installAsset("websocket/" + op, "/adapters/websocket/" + op + ".json");
		}
	}

	// ========== Configuration and lifecycle ==========

	@Override
	public void configure(AMap<AString, ACell> config, boolean strict) {
		long limit = DEFAULT_MAX_PER_USER;
		if (config != null) {
			if (strict) for (var entry : config.entrySet()) {
				if (!K_MAX_PER_USER.equals(entry.getKey())) {
					String key = String.valueOf(entry.getKey());
					throw new ConfigurationException(UNKNOWN_SETTING.formatted(key, NearestNames.hint(key, List.of(K_MAX_PER_USER.toString()))));
				}
			}
			ACell given = config.get(K_MAX_PER_USER);
			if (given != null) {
				if (!(given instanceof CVMLong l) || l.longValue() < 1) throw new ConfigurationException(BAD_LIMIT.formatted(given));
				limit = l.longValue();
			}
		}
		maxPerUser = limit;
	}

	@Override
	public AMap<AString, ACell> publicConfig() { return publicConfig(K_MAX_PER_USER.toString()); }

	/** Opens every socket kept in the adapter's state. */
	@Override
	public synchronized void start() {
		if (running) return;
		running = true;
		AMap<AString, ACell> users = RT.ensureMap(adapterState().read(K_USERS.toString()));
		if (users == null) return;
		for (var user : users.entrySet()) {
			AString owner = user.getKey();
			AMap<AString, ACell> sockets = RT.ensureMap(user.getValue());
			if (sockets == null) continue;
			for (var entry : sockets.entrySet()) {
				AMap<AString, ACell> record = RT.ensureMap(entry.getValue());
				if (record == null) continue;
				// Its agent may have been deleted while this adapter was not loaded
				AString agentId = Engine.agentIdIn(owner, caller(record));
				if (agentId != null && engine.getAgent(owner, agentId) == null) {
					adapterState().delete(adapterState().userPath(owner, entry.getKey().toString()));
				} else {
					open(owner, entry.getKey(), record);
				}
			}
		}
	}

	@Override
	public synchronized void stop() {
		running = false;
		closeLive(socket -> true);
	}

	@Override
	public void close() { stop(); }

	/** Caller holds this. */
	private AgentSocket open(AString owner, AString name, AMap<AString, ACell> record) {
		AgentSocket socket = new AgentSocket(this, owner, name, record, settings);
		live.put(new Key(owner, name), socket);
		socket.start();
		return socket;
	}

	private synchronized void closeLive(Predicate<AgentSocket> which) {
		live.values().removeIf(socket -> {
			if (!which.test(socket)) return false;
			socket.close();
			return true;
		});
	}

	// ========== Deletion ==========

	@Override
	public void deleteUserState(AString did, AdapterState state) { state.delete(state.userPath(did, "")); }

	@Override
	public void onUserDeleted(AString did, AMap<AString, ACell> previousUser) {
		closeLive(socket -> socket.owner.equals(did));
	}

	@Override
	public void deleteAgentState(AString agentDID, AdapterState state) {
		AString owner = Principals.userOf(agentDID);
		for (var entry : sockets(state, owner).entrySet()) {
			if (agentDID.equals(caller(RT.ensureMap(entry.getValue())))) state.delete(state.userPath(owner, entry.getKey().toString()));
		}
	}

	@Override
	public void onAgentDeleted(AString agentDID) {
		closeLive(socket -> agentDID.equals(caller(socket.record)));
	}

	// ========== Operations ==========

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String op = getSubOperation(meta);
		return CompletableFuture.supplyAsync(() -> {
			if (ctx.getUserDID() == null || ctx.getAuthorityDID() == null) throw new AuthException(AUTHENTICATION_REQUIRED);
			return switch (op) {
				case "connect" -> connect(ctx, input);
				case "send" -> send(ctx, input);
				case "receive" -> receive(ctx, input);
				case "list" -> CompletableFuture.completedFuture(list(ctx));
				case "close" -> CompletableFuture.completedFuture(close(ctx, input));
				default -> throw new UnsupportedException("Unsupported websocket operation: " + op);
			};
		}, VIRTUAL_EXECUTOR).thenCompose(result -> result);
	}

	/** A connect passes on its {@code input}, which the socket keeps for each message it hands its operation. */
	@Override
	public PassedInput passesOn(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		if (!"connect".equals(getSubOperation(meta))) return null;
		return new PassedInput(Fields.INPUT, RT.ensureString(RT.getIn(input, Fields.OPERATION)), ctx, false);
	}

	private CompletableFuture<ACell> connect(RequestContext ctx, ACell input) {
		AString owner = ctx.getUserDID();
		AString name = requireName(input);
		engine.requireAuthority(ctx, resource(name), Abilities.WEBSOCKET_MANAGE);
		AMap<AString, ACell> kept = settings(ctx, input);
		// Refuse now what every connection would be refused, and keep the address as it was checked
		kept = kept.assoc(Fields.URL, Strings.create(target(ctx, kept).uri().toString()));
		AString operation = RT.ensureString(kept.get(Fields.OPERATION));
		if (operation != null) engine.jobs().resolveOperation(operation, ctx);
		AMap<AString, ACell> state = Engine.stateOf(ctx);
		engine.contextOf(owner, state);
		AMap<AString, ACell> record = kept.assoc(Fields.CONTEXT, state).assoc(Fields.CREATED, CVMLong.create(now()));

		AgentSocket socket;
		synchronized (this) {
			if (!running) throw new UnavailableException(NOT_RUNNING);
			long limit = maxPerUser;
			adapterState(owner).withDefault(Maps.empty()).execute(draft -> {
				AMap<AString, ACell> sockets = sockets(draft, owner);
				if (sockets.containsKey(name)) throw new ConflictException(SOCKET_EXISTS.formatted(name));
				if (sockets.count() >= limit) throw new InvalidInputException(TOO_MANY.formatted(sockets.count()));
				draft.write(draft.userPath(owner, name.toString()), record);
			});
			socket = open(owner, name, record);
		}
		return socket.tried().toCompletableFuture().copy()
			.completeOnTimeout(null, CONNECT_WAIT_MILLIS, TimeUnit.MILLISECONDS).thenApply(done -> socket.status());
	}

	private CompletableFuture<ACell> send(RequestContext ctx, ACell input) {
		AString name = requireName(input);
		engine.requireAuthority(ctx, resource(name), Abilities.WEBSOCKET_SEND);
		AgentSocket socket = require(ctx, name);
		ACell message = RT.getIn(input, Fields.MESSAGE);
		if (message == null) throw new InvalidInputException(MESSAGE_REQUIRED);
		// Whoever opened it, what is sent is this caller's, to that address
		engine.requireOutboundSocket(ctx, RT.ensureString(socket.record.get(Fields.URL)).toString());
		String text = (message instanceof AString s) ? s.toString() : JSON.toString(message);
		CVMLong before = CVMLong.create(socket.last());
		return socket.send(text).thenApply(sent -> Maps.of(Fields.NAME, name, K_LAST, before));
	}

	private CompletableFuture<ACell> receive(RequestContext ctx, ACell input) {
		AString name = requireName(input);
		engine.requireAuthority(ctx, resource(name), Capability.CRUD_READ);
		long after = number(input, K_AFTER, 0, Long.MAX_VALUE, 0);
		long limit = number(input, Fields.LIMIT, 1, AgentSocket.MAX_KEPT, DEFAULT_LIMIT);
		long wait = number(input, Fields.WAIT, 0, MAX_WAIT_MILLIS, 0);
		return require(ctx, name).receive(after, (int) limit, wait);
	}

	private ACell list(RequestContext ctx) {
		AVector<ACell> shown = Vectors.empty();
		for (var entry : statuses(ctx.getUserDID()).entrySet()) {
			if (engine.authorityMayCover(ctx, resource(entry.getKey()), Capability.CRUD_READ)) shown = shown.conj(entry.getValue());
		}
		return Maps.of(K_SOCKETS, shown);
	}

	/** What {@code list} shows of each of {@code owner}'s sockets, by name. */
	private AMap<AString, ACell> statuses(AString owner) {
		AMap<AString, ACell> statuses = Maps.empty();
		for (var entry : sockets(adapterState(), owner).entrySet()) {
			AString name = entry.getKey();
			AgentSocket socket = live.get(new Key(owner, name));
			statuses = statuses.assoc(name, (socket == null) ? view(name, RT.ensureMap(entry.getValue())) : socket.status());
		}
		return statuses;
	}

	/** What a user sees of its sockets at {@code x/websocket}: what {@code list} shows of each, by name. A snapshot, so read-only. */
	@Override
	public AForkableCursor<ACell> latticeView(AString owner, RequestContext ctx) {
		return (owner == null) ? null : Cursors.create((ACell) statuses(owner));
	}

	private ACell close(RequestContext ctx, ACell input) {
		AString owner = ctx.getUserDID();
		AString name = requireName(input);
		engine.requireAuthority(ctx, resource(name), Abilities.WEBSOCKET_MANAGE);
		synchronized (this) {
			if (!adapterState(owner).delete(adapterState().userPath(owner, name.toString()))) throw notFound(name);
			AgentSocket socket = live.remove(new Key(owner, name));
			if (socket != null) socket.close();
		}
		return Maps.of(Fields.NAME, name, K_CLOSED, CVMBool.TRUE);
	}

	// ========== What a socket does as its principal ==========

	long now() { return engine.currentTimestamp().longValue(); }

	/** Where a socket connects, asked before each connection, so each is checked as its principal stands then. */
	SocketTarget target(AgentSocket socket) {
		return target(engine.contextOf(socket.owner, RT.ensureMap(socket.record.get(Fields.CONTEXT))), socket.record);
	}

	private SocketTarget target(RequestContext ctx, AMap<AString, ACell> record) {
		URI uri = engine.requireOutboundSocket(ctx, RT.ensureString(record.get(Fields.URL)).toString());
		Map<String, String> headers = new LinkedHashMap<>();
		for (var entry : map(record.get(Fields.HEADERS)).entrySet()) headers.put(entry.getKey().toString(), entry.getValue().toString());
		for (var entry : map(record.get(Fields.SECRET_HEADERS)).entrySet()) {
			headers.put(entry.getKey().toString(), OutboundCredentials.secret(engine, ctx, entry.getValue().toString(),
				Fields.SECRET_HEADERS.toString(), uri.toString()));
		}
		AString bearer = RT.ensureString(record.get(Fields.BEARER_SECRET));
		if (bearer != null) headers.put("Authorization", OutboundCredentials.bearer(engine, ctx, bearer.toString(), uri.toString()));
		List<String> protocols = new ArrayList<>();
		AVector<ACell> offered = RT.ensureVector(record.get(K_PROTOCOLS));
		if (offered != null) for (ACell protocol : offered) protocols.add(protocol.toString());
		return new SocketTarget(uri, headers, protocols);
	}

	/**
	 * Hands on a message a socket received: to the operation it names, or the
	 * session that opened it, or nobody. The next message is read when the
	 * returned stage completes, so a socket runs one operation at a time.
	 */
	CompletionStage<?> handle(AgentSocket socket, long id, long time, String text) {
		AMap<AString, ACell> record = socket.record;
		AString operation = RT.ensureString(record.get(Fields.OPERATION));
		if (operation != null) {
			RequestContext ctx = engine.contextOf(socket.owner, RT.ensureMap(record.get(Fields.CONTEXT)))
				.via(ADAPTER, source(socket, id), text());
			AMap<AString, ACell> input = map(record.get(Fields.INPUT)).assoc(K_SOCKET, socket.name)
				.assoc(Fields.MESSAGE, Strings.create(text));
			return engine.jobs().invokeOperation(operation, input, ctx).future();
		}
		Blob session = Ids.stored(record.get(Fields.SESSION_ID));
		if (session != null) deliver(socket, session, id, text);
		return null;
	}

	/** Adds a message to the session that opened the socket, as from the socket and never as from its owner, and wakes the agent. */
	private void deliver(AgentSocket socket, Blob sessionId, long id, String text) {
		AString agentId = Engine.agentIdIn(socket.owner, caller(socket.record));
		Agent agent = (agentId == null) ? null : engine.getAgent(socket.owner, agentId);
		Session session = (agent == null) ? null : agent.session(sessionId);
		if (session == null) throw new UnavailableException(SESSION_GONE);
		AVector<ACell> waiting = session.pending();
		if (waiting != null && waiting.count() >= MAX_SESSION_WAITING) throw new UnavailableException(SESSION_BUSY.formatted(waiting.count()));
		AMap<AString, ACell> message = Maps.of(K_SOCKET, socket.name, Fields.ID, CVMLong.create(id));
		message = (text.length() <= MAX_SESSION_TEXT) ? message.assoc(Fields.TEXT, Strings.create(text))
			: message.assoc(Fields.TEXT, Strings.create(head(text))).assoc(K_TRUNCATED, CVMBool.TRUE);
		RequestContext from = sourceContext(socket.name.toString(), source(socket, id), text());
		if (!(engine.getAdapter("agent") instanceof AgentAdapter agents)
				|| !agents.deliverSessionMessage(from, socket.owner, agentId, sessionId, message)) {
			throw new UnavailableException(SESSION_GONE);
		}
	}

	/** The start of a long message, never half of a character. */
	private static String head(String text) {
		int end = Character.isHighSurrogate(text.charAt(MAX_SESSION_TEXT - 1)) ? MAX_SESSION_TEXT - 1 : MAX_SESSION_TEXT;
		return text.substring(0, end);
	}

	private static AMap<AString, ACell> source(AgentSocket socket, long id) {
		return Maps.of(K_SOCKET, socket.name, Fields.ID, CVMLong.create(id));
	}

	private static RouteText text() { return RouteText.of("a message received on a WebSocket"); }

	// ========== Records ==========

	/** The capability resource a socket is: {@code x/websocket/<name>} in its namespace. */
	public static AString resource(AString name) { return Strings.create("x/" + NAME + "/" + name); }

	/** What the operations show of a socket's record: no credential reference, and no query, which may hold one. */
	static AMap<AString, ACell> view(AString name, AMap<AString, ACell> record) {
		URI url = URI.create(record.get(Fields.URL).toString());
		AMap<AString, ACell> view = Maps.of(Fields.NAME, name,
			Fields.URL, Strings.create(url.getScheme() + "://" + url.getRawAuthority() + url.getRawPath()),
			Fields.CALLER, caller(record), Fields.CREATED, record.get(Fields.CREATED));
		ACell operation = record.get(Fields.OPERATION);
		if (operation != null) view = view.assoc(Fields.OPERATION, operation);
		ACell session = record.get(Fields.SESSION_ID);
		return (session == null) ? view : view.assoc(Fields.SESSION_ID, session);
	}

	/** The principal that opened the socket, as which it acts. */
	private static AString caller(AMap<AString, ACell> record) {
		return RT.ensureString(RT.getIn(record, Fields.CONTEXT, Fields.FRAME, Fields.AUTHORITY));
	}

	private static AMap<AString, ACell> sockets(AdapterState state, AString owner) {
		return map(state.read(state.userPath(owner, "")));
	}

	/** What is kept for {@code owner}, or null. */
	ACell stored(AString owner) { return adapterState().read(adapterState().userPath(owner, "")); }

	private static AMap<AString, ACell> map(ACell value) {
		AMap<AString, ACell> map = RT.ensureMap(value);
		return (map == null) ? Maps.empty() : map;
	}

	private AgentSocket require(RequestContext ctx, AString name) {
		AgentSocket socket = live.get(new Key(ctx.getUserDID(), name));
		if (socket == null) throw notFound(name);
		return socket;
	}

	private static NotFoundException notFound(AString name) {
		return new NotFoundException(SOCKET_NOT_FOUND.formatted(name), name.toString());
	}

	// ========== Input ==========

	private static AString requireName(ACell input) {
		AString name = RT.ensureString(RT.getIn(input, Fields.NAME));
		// 'g' is how a principal names its agents, which a socket's own principal must not read as
		if (name == null || !SOCKET_NAME.matcher(name.toString()).matches() || "g".equals(name.toString())) {
			throw new InvalidInputException(NAME_INVALID);
		}
		return name;
	}

	/** The part of {@code connect}'s input a socket keeps, checked. */
	private AMap<AString, ACell> settings(RequestContext ctx, ACell input) {
		AString url = text(input, Fields.URL);
		if (url == null) throw new InvalidInputException(URL_REQUIRED);
		AMap<AString, ACell> kept = Maps.of(Fields.URL, url);
		AMap<AString, ACell> headers = headers(input, Fields.HEADERS);
		AMap<AString, ACell> secretHeaders = headers(input, Fields.SECRET_HEADERS);
		AString bearer = text(input, Fields.BEARER_SECRET);
		Set<String> names = new java.util.HashSet<>();
		if (bearer != null) names.add("authorization");
		for (var entry : secretHeaders.entrySet()) addHeader(names, entry.getKey());
		for (var entry : headers.entrySet()) {
			addHeader(names, entry.getKey());
			if (CREDENTIAL_HEADERS.contains(lower(entry.getKey()))) throw new InvalidInputException(CREDENTIAL_HEADER.formatted(entry.getKey()));
		}
		if (!headers.isEmpty()) kept = kept.assoc(Fields.HEADERS, headers);
		if (!secretHeaders.isEmpty()) kept = kept.assoc(Fields.SECRET_HEADERS, secretHeaders);
		if (bearer != null) kept = kept.assoc(Fields.BEARER_SECRET, bearer);

		ACell protocols = RT.getIn(input, K_PROTOCOLS);
		if (protocols != null) {
			if (!(protocols instanceof AVector<?> offered)) throw badField(K_PROTOCOLS, "a list of names");
			for (ACell protocol : offered) if (!(protocol instanceof AString)) throw badField(K_PROTOCOLS, "a list of names");
			if (!offered.isEmpty()) kept = kept.assoc(K_PROTOCOLS, protocols);
		}

		AString operation = text(input, Fields.OPERATION);
		ACell fixed = RT.getIn(input, Fields.INPUT);
		if (fixed != null && !(fixed instanceof AMap)) throw badField(Fields.INPUT, "an object");
		ACell notify = RT.getIn(input, K_NOTIFY);
		if (notify != null && !(notify instanceof CVMBool)) throw badField(K_NOTIFY, "true or false");
		if (operation != null) {
			if (CVMBool.TRUE.equals(notify)) throw new InvalidInputException(NOTIFY_OR_OPERATION);
			kept = kept.assoc(Fields.OPERATION, operation);
			return (fixed == null) ? kept : kept.assoc(Fields.INPUT, fixed);
		}
		// An agent's socket speaks to the conversation that opened it unless it asks otherwise
		Blob session = (Engine.agentIdIn(ctx.getUserDID(), ctx.getAuthorityDID()) == null) ? null : ctx.getSessionId();
		if (session == null && CVMBool.TRUE.equals(notify)) throw new InvalidInputException(NOTIFY_NEEDS_SESSION);
		return (session == null || CVMBool.FALSE.equals(notify)) ? kept : kept.assoc(Fields.SESSION_ID, session);
	}

	private static void addHeader(Set<String> names, AString name) {
		if (!HEADER_NAME.matcher(name.toString()).matches()) throw new InvalidInputException(BAD_HEADER.formatted(name));
		if (!names.add(lower(name))) throw new InvalidInputException(TWO_HEADERS.formatted(name));
	}

	private static String lower(AString name) { return name.toString().toLowerCase(Locale.ROOT); }

	private static AMap<AString, ACell> headers(ACell input, AString field) {
		ACell given = RT.getIn(input, field);
		if (given == null) return Maps.empty();
		if (!(given instanceof AMap)) throw badField(field, "an object of header names and text");
		AMap<AString, ACell> headers = RT.ensureMap(given);
		for (var entry : headers.entrySet()) {
			if (!(entry.getValue() instanceof AString)) throw badField(field, "an object of header names and text");
		}
		return headers;
	}

	private static AString text(ACell input, AString field) {
		ACell value = RT.getIn(input, field);
		if (value == null) return null;
		if (!(value instanceof AString s) || s.isEmpty()) throw badField(field, "text");
		return s;
	}

	private static long number(ACell input, AString field, long min, long max, long absent) {
		ACell value = RT.getIn(input, field);
		if (value == null) return absent;
		if (!(value instanceof CVMLong l) || l.longValue() < min || l.longValue() > max) {
			throw badField(field, (max == Long.MAX_VALUE) ? "a number from " + min : "a number from " + min + " to " + max);
		}
		return l.longValue();
	}

	private static InvalidInputException badField(AString field, String expected) {
		return new InvalidInputException(BAD_FIELD.formatted(field, expected));
	}
}
