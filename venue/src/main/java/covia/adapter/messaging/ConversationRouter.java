package covia.adapter.messaging;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.adapter.AgentAdapter;
import covia.adapter.messaging.ChannelAuthentication.Channel;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.AgentAddress;
import covia.venue.Engine;
import covia.venue.Ids;
import covia.venue.RequestContext;

/**
 * Provider-independent Job routing and per-conversation ordering. Transport
 * authentication/admission must happen before enqueueing. This in-memory queue
 * is not a durable inbox and must not be used as a webhook acknowledgement.
 *
 * <p>Every message comes from a principal. The provider passes each message's
 * verified {@link ChannelAuthentication.Channel} beside it, and the binding
 * authenticates it ({@link ChannelAuthentication#authenticate}): the request
 * runs as the identified principal, carrying the authentication record. The
 * message itself is the sender's content only.</p>
 */
public final class ConversationRouter {
	private static final String AGENT_CHAT = "v/ops/agent/chat";
	private static final AString[] TEXT_KEYS = {
		Fields.TEXT, Fields.RESPONSE, Strings.intern("content"), Fields.MESSAGE, Fields.RESULT };
	private final Engine engine;
	private final MessagingBotSpec spec;
	private final AString principal;
	private final Predicate<AMap<AString, ACell>> lists;
	private final ConversationSessions sessions;
	private final ConcurrentHashMap<String, CompletableFuture<Void>> tails = new ConcurrentHashMap<>();

	/** A binding whose identified senders come from its user. */
	public ConversationRouter(Engine engine, MessagingBotSpec spec, ConversationSessions sessions) {
		this(engine, spec, null, sessions);
	}

	/**
	 * @param principal who the binding's identified senders come from: the
	 *        principal that set it up, which may be an agent of its user; null for
	 *        the binding's user
	 */
	public ConversationRouter(Engine engine, MessagingBotSpec spec, AString principal, ConversationSessions sessions) {
		this(engine, spec, principal, sessions, spec::lists);
	}

	/**
	 * @param lists whether the binding lists a verified sender, for a provider whose
	 *        listing holds state of its own; otherwise {@link MessagingBotSpec#lists}
	 */
	public ConversationRouter(Engine engine, MessagingBotSpec spec, AString principal, ConversationSessions sessions,
			Predicate<AMap<AString, ACell>> lists) {
		this.engine = Objects.requireNonNull(engine);
		this.spec = Objects.requireNonNull(spec);
		this.principal = principal;
		this.sessions = Objects.requireNonNull(sessions);
		this.lists = Objects.requireNonNull(lists);
	}

	/** Serializes submitted work per conversation. Delivery callers enqueue intake only; replies run independently. */
	public CompletableFuture<Void> enqueue(String conversation, Runnable work) {
		Objects.requireNonNull(conversation);
		Objects.requireNonNull(work);
		CompletableFuture<Void> next = new CompletableFuture<>();
		// Publish the tail before starting work. Completion/cleanup inside compute
		// can otherwise race insertion or recursively modify ConcurrentHashMap.
		CompletableFuture<Void> previous = tails.put(conversation, next);
		if (previous == null) previous = CompletableFuture.completedFuture(null);
		next.whenComplete((result, failure) -> tails.remove(conversation, next));
		previous.handleAsync((result, failure) -> {
			try { sessions.requireCurrentUser(); work.run(); next.complete(null); }
			catch (Throwable t) { next.completeExceptionally(t); }
			return null;
		}, AAdapter.VIRTUAL_EXECUTOR);
		return next.copy();
	}

	public boolean isIdle(String conversation) {
		CompletableFuture<Void> tail = tails.get(conversation);
		return tail == null || tail.isDone();
	}

	/** Completes when the work queued for this conversation so far has finished, whether or not it failed. */
	public CompletableFuture<Void> whenIdle(String conversation) {
		CompletableFuture<Void> tail = tails.get(conversation);
		return (tail == null) ? CompletableFuture.completedFuture(null) : tail.handle((result, failure) -> null);
	}

	/** Whether the agent already holds this conversation: a stored session, or a turn queued or running. */
	public boolean holds(String conversation) {
		return spec.routesToAgent() && (!isIdle(conversation) || sessions.get(conversation) != null);
	}

	/** Call within this conversation's queued turn, for a message that came
	 * through {@code channel}. */
	public ACell chat(String conversation, ACell message, Channel channel) {
		Blob sid = sessions.get(conversation);
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, agentAddress(), Fields.MESSAGE, message);
		if (sid != null) input = input.assoc(Fields.SESSION_ID, sid);
		// The binding chose the session, from its own conversation map: whoever in
		// the conversation sent this may add to it (security#52).
		RequestContext ctx = context(channel).withVenueSession();
		ACell result;
		try {
			result = run(AGENT_CHAT, input, ctx);
		} catch (RuntimeException e) {
			if (sid == null || !isUnknownSession(e)) throw e;
			sessions.remove(conversation);
			result = run(AGENT_CHAT, input.dissoc(Fields.SESSION_ID), ctx);
		}
		Blob newSession = Ids.stored(RT.getIn(result, Fields.SESSION_ID));
		if (newSession != null && !Objects.equals(newSession, sid)) sessions.put(conversation, newSession);
		return RT.getIn(result, Fields.RESPONSE);
	}

	/** Whether this binding's agent takes a message on {@code channel} by atomic
	 * session delivery: a local agent, or one that cannot take it at all, whose
	 * delivery is then refused once. False for an external agent facade, which
	 * keeps its claimed-chat protocol. */
	public boolean supportsSessionDelivery(Channel channel) {
		return engine.getAdapter("agent") instanceof AgentAdapter adapter
			&& (deliveryRefusal(channel) != null || adapter.supportsSessionDelivery(context(channel), agentAddress()));
	}

	/** Null when this binding's agent can take a message on {@code channel} now,
	 * from whoever it comes from; otherwise why not. */
	public String deliveryRefusal(Channel channel) {
		if (!(engine.getAdapter("agent") instanceof AgentAdapter adapter)) return null;
		RequestContext asker;
		try {
			asker = context(channel);
		} catch (AuthException refused) {
			return refused.getMessage();
		}
		return adapter.sessionDeliveryRefusal(asker, agentAddress());
	}

	/** Hands a message to the agent without waiting for its reply. The participant
	 * and session map commit with the input. Returns the chat Job when the agent
	 * took the message, null when the participant had taken it already; throws
	 * {@link JobFailedException} when the agent refused it, after one retry on a
	 * new session when the conversation's saved session has gone. */
	public Job deliver(String conversation, ACell message, Channel channel, RequestContext.SessionDelivery delivery) {
		AgentAdapter adapter = (AgentAdapter) engine.getAdapter("agent");
		// Registration/deletion also takes Engine before the binding lock. Keep
		// stop/delete from racing the transaction's publication of private state.
		AgentAdapter.SessionAdmission admission;
		synchronized (engine) {
			admission = sessions.mutate(() -> admitLocked(adapter, conversation, message, channel, delivery));
		}
		return adapter.finishDelivery(admission);
	}

	private AgentAdapter.SessionAdmission admitLocked(AgentAdapter adapter, String conversation, ACell message, Channel channel, RequestContext.SessionDelivery delivery) {
		Blob sid = sessions.get(conversation);
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, agentAddress(), Fields.MESSAGE, message);
		if (sid != null) input = input.assoc(Fields.SESSION_ID, sid);
		RequestContext ctx = context(channel).withVenueSession().withSessionDelivery((draft, session, job) -> {
			boolean applied = delivery.accept(draft, session, job);
			if (applied) sessions.put(draft, conversation, session);
			return applied;
		});
		try {
			return adapter.admitToSession(input, ctx);
		} catch (JobFailedException refused) {
			if (sid == null || !isUnknownSession(refused)) throw refused;
			return adapter.admitToSession(input.dissoc(Fields.SESSION_ID), ctx);
		}
	}

	/** Observe a delivered chat independently of intake. A duplicate has no reply.
	 * Providers retain responsibility for checking their lifecycle before sending. */
	public static void onResponse(Job job, Consumer<ACell> reply, Consumer<Throwable> failure) {
		if (job == null) return;
		job.future().whenCompleteAsync((result, error) -> {
			try {
				if (error != null) throw new JobFailedException(job);
				reply.accept(RT.getIn(result, Fields.RESPONSE));
			} catch (Throwable t) { failure.accept(t); }
		}, AAdapter.VIRTUAL_EXECUTOR);
	}

	/** Call within the same queue as chat, so a reset cannot race an in-flight turn. */
	public void reset(String conversation) { sessions.remove(conversation); }

	/** The binding's principal as it acts now for the binding's user
	 * ({@link Engine#context(AString, AString)}): who its listed senders, and its
	 * own work, come from. */
	public RequestContext context() {
		return carried(bindingContext());
	}

	/** The recorded creator, null for the binding's user. */
	AString creator() { return principal; }

	RequestContext bindingContext() {
		sessions.requireCurrentUser();
		return engine.context(spec.userDID(engine), principal());
	}

	/** {@code ctx} started at this binding: its route's first record is the binding's, vouching for {@code ctx}'s principal. */
	private RequestContext carried(RequestContext ctx) {
		AString method = Strings.create(sessions.adapterName());
		AMap<AString, ACell> step = ChannelAuthentication.step(engine, spec, method);
		return ctx.via(method, step, ChannelAuthentication.text(step));
	}

	private AString principal() {
		return principal != null ? principal : spec.userDID(engine);
	}

	/**
	 * Who a message that came through {@code channel} comes from, authenticated by
	 * this binding ({@link ChannelAuthentication#authenticate}): its principal for a
	 * listed sender, the public principal for any other on an open binding. The
	 * context carries the authentication record.
	 *
	 * A provider event with no sender at all (a poll, say) is anonymous on an
	 * open binding and carries no record, but the binding still carried it, so
	 * its route names the binding.
	 *
	 * @throws AuthException for a sender the binding does not admit, or an
	 *         anonymous sender while public access is off
	 */
	public RequestContext context(Channel channel) {
		sessions.requireCurrentUser();
		if (channel == null) {
			if (!spec.open()) throw new AuthException(ChannelAuthentication.NOT_ADMITTED);
			return carried(engine.context(engine.publicPrincipal()));
		}
		return engine.channelContext(spec.userDID(engine), ChannelAuthentication.authenticate(engine, spec, principal(),
			lists.test(channel.sender()), channel));
	}

	/** The binding's agent ({@link AgentAddress#parse}). A relative reference names
	 * an agent of the binding's user, wherever the message comes from. */
	private AgentAddress agent() {
		return AgentAddress.parse(spec.userDID(engine), Strings.create(spec.agent()));
	}

	/** The binding's agent as a full address, {@code <owner>/g/<agentId>}. */
	private AString agentAddress() {
		return agent().address();
	}

	/**
	 * The context the binding stores what a message brings under: its media, in
	 * the binding's user's drive named for the adapter
	 * ({@link MessagingMedia#ensureOwnerDirectory}). Storing what arrives is the
	 * adapter's own work, not the agent's act, so it is the binding's user
	 * narrowed to writing that one drive: the agent needs no grant on it, and the
	 * write reaches nothing else.
	 */
	public RequestContext intakeContext() {
		sessions.requireCurrentUser();
		AString user = spec.userDID(engine);
		return carried(engine.context(user, user)).narrowedTo(Vectors.of(Capability.create(
			Strings.create("dlfs/" + sessions.adapterName()), Capability.CRUD_WRITE)));
	}

	/**
	 * The context the binding's work for its agent runs under — processing a
	 * message's media, formatting the reply: the agent itself, bounded by its
	 * caps, when the binding's principal controls it (is its owner, or the
	 * agent); otherwise the binding's principal, since nobody else may make an
	 * agent act.
	 */
	public RequestContext agentContext() {
		AgentAddress agent = agent();
		AString self = principal();
		if (!self.equals(agent.owner()) && !self.equals(agent.did())) return context();
		sessions.requireCurrentUser();
		return carried(engine.context(agent.owner(), agent.did()));
	}

	/** Run an operation as the binding's own work. */
	public ACell runOperation(String operation, ACell input) {
		return run(operation, input, context());
	}

	/** Run an operation as the binding's work for its agent ({@link #agentContext()}). */
	public ACell runForAgent(String operation, ACell input) {
		return run(operation, input, agentContext());
	}

	/** Run the binding's operation for a provider's message, from whoever it comes
	 * from ({@link #context(Channel)}). */
	public ACell runOperation(String operation, ACell input, Channel channel) {
		return run(operation, input, context(channel));
	}

	private ACell run(String operation, ACell input, RequestContext ctx) {
		Job job = engine.jobs().callOperation(operation, input, ctx);
		ACell result = job.awaitResult();
		if (job.getStatus() != Status.COMPLETE) {
			throw new JobFailedException(job);
		}
		return result;
	}

	/** Operation reply policy: null means no reply. */
	public String operationReply(ACell result) {
		if (spec.silent()) return null;
		String fixed = spec.fixedReply();
		return fixed != null ? fixed : responseText(result);
	}

	/** The reply to post, or null for none: an agent that ended its turn without one, or a result with no text. */
	public static String responseText(ACell value) {
		String text = renderText(value);
		return text == null || text.isBlank() ? null : text;
	}

	public static String renderText(ACell value) {
		if (value == null) return null;
		if (value instanceof AString text) return text.toString();
		if (value instanceof AMap<?, ?> map) for (AString key : TEXT_KEYS) {
			ACell v = RT.getIn(map, key);
			if (v instanceof AString text) return text.toString();
		}
		return JSON.printPretty(value).toString();
	}

	/** Unambiguous opaque key, e.g. Slack installation + channel + thread timestamp. */
	public static String key(String... components) {
		StringBuilder result = new StringBuilder();
		for (String component : components) {
			Objects.requireNonNull(component);
			result.append(component.length()).append(':').append(component);
		}
		return result.toString();
	}

	static boolean isUnknownSession(Throwable t) {
		for (Throwable cause = t; cause != null && cause.getCause() != cause; cause = cause.getCause()) {
			if (cause instanceof JobFailedException failure
					&& AgentAdapter.UNKNOWN_SESSION_CODE.equals(failure.getErrorCode())) return true;
		}
		return false;
	}
}
