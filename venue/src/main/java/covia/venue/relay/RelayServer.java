package covia.venue.relay;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.exception.RateLimitException;
import covia.utils.LongPoll;
import covia.venue.VenueClock;
import covia.venue.api.ApiErrors;
import covia.venue.auth.AuthResult;
import covia.venue.auth.VenueAuthenticator;
import covia.venue.relay.RelayException.Ending;
import covia.venue.server.AuthMiddleware;
import covia.venue.socket.SocketConnection;
import covia.venue.socket.SocketEnd;
import covia.venue.socket.SocketListener;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.security.RouteRole;

/**
 * The public side of a relay (RELAY.md): private venues open links to it, and it
 * passes requests down them and brings the answers back.
 *
 * <p>It relays and does not queue. A call is handed over once, at most, and
 * always ends: with its answer, or with a {@link RelayException} that says
 * whether the private venue may have run it. Nothing a call carries is logged,
 * or kept once it ends, and a restart forgets every link.</p>
 *
 * <p>A private venue is known by the identity its link signed in with, and has
 * one link at a time: the newest. All of it is in this process, so a call must
 * come to the server its venue is linked to.</p>
 */
public final class RelayServer implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(RelayServer.class);

	public static final String NOT_CONNECTED = "The private venue is not connected, so the call did not reach it";
	public static final String LINK_LOST = "The link to the private venue was lost before it answered, so it may have run the call";
	public static final String TIMED_OUT = "The private venue did not answer in time, and may have run the call";
	public static final String ANSWER_TOO_LARGE = "The private venue ran the call, but its answer is too large to relay";
	public static final String ANSWER_NOT_CARRIED = "The private venue ran the call, but the relay is carrying all it can";
	public static final String REQUEST_TOO_LARGE = "The request is too large to relay: its limit is %d bytes";
	public static final String TOO_MANY_CALLS = "The private venue has too many calls in progress";
	public static final String RELAY_FULL = "The relay is carrying all it can, so the call did not reach the private venue";
	public static final String SIGN_IN = "A relay link must sign in as the venue it is for";
	public static final String NO_PROCESS = "A relay link must name its process in " + RelayWire.PROCESS;
	public static final String POST_TOO_LARGE = "The post is larger than the relay takes";
	public static final String DISPLACED = "Another process has this venue's link";
	public static final String NOT_WAITING = "No call of this venue is waiting for that answer";

	/** How long a link too old to keep may go on while it is never idle. */
	static final long RENEW_WITHIN_MILLIS = 60 * 60_000;
	private static final String RENEWING = "Open a new link", REPLACING = "Replaced by a newer link",
		DROPPING = "This venue may not have a link", STOPPING = "The relay is stopping",
		WAITED = "Nothing was heard on the link";

	private final RelaySettings settings;
	private final VenueClock clock;
	private final Function<AString, String> admission;

	// Guarded by this
	private final Map<AString, Peer> peers = new HashMap<>();
	private final Map<AString, Call> calls = new HashMap<>();
	/** The process that last said it was leaving, by venue, for as long as a poll it had sent before may still come. */
	private final Map<AString, String> left = new HashMap<>();
	private long held;
	private boolean closed;

	/** Told after each change of state, so a test can wait for one. */
	volatile Runnable changed = () -> {};

	/**
	 * @param admission why a venue may not have a link, or null when it may; asked when one opens, before each
	 *        call, and every so often while one is open. It may block.
	 */
	public RelayServer(RelaySettings settings, Function<AString, String> admission) {
		this.settings = Objects.requireNonNull(settings, "settings");
		this.admission = Objects.requireNonNull(admission, "admission");
		this.clock = settings.socket().clock();
	}

	/**
	 * Adds the route private venues open their links on, by WebSocket or by poll.
	 *
	 * @param roles the route's features: {@code AUTHENTICATED_IDENTITY} or {@code ADMITTED_USER}, which say who is
	 *        calling, and {@code RATE_LIMITED}
	 */
	public void register(RoutesConfig routes, String path, RouteRole... roles) {
		routes.wsBeforeUpgrade(path, ctx -> {
			if (!admitted(ctx)) ctx.skipRemainingHandlers();
		});
		routes.ws(path, ws -> SocketConnection.serve(ws, settings.socketFor(settings.maxCalls()), opening -> {
			AuthResult caller = VenueAuthenticator.resultOf(opening);
			return new SocketLink(caller.authenticatedIdentity(), opening.header(RelayWire.PROCESS));
		}), roles);
		routes.post(path, this::post, roles);
	}

	/** Whether a venue has a link, or had one a moment ago and is expected back. */
	public synchronized boolean connected(AString venue) { return peers.containsKey(venue); }

	/** The process whose link a venue has, or null while it has none. */
	synchronized String process(AString venue) {
		Peer peer = peers.get(venue);
		return (peer == null || peer.link == null) ? null : peer.link.process;
	}

	/**
	 * Passes a request to a private venue, once.
	 *
	 * @return its answer. Fails with {@link RelayException} when there is none, and, before anything is sent, with
	 *         {@link InvalidInputException} for a request too large and {@link RateLimitException} for a venue with
	 *         too many calls in progress
	 */
	public CompletableFuture<RelayAnswer> call(AString venue, RelayRequest request) {
		long size = Strings.create(request.body()).count();
		if (size > settings.maxRequest()) {
			return CompletableFuture.failedFuture(new InvalidInputException(REQUEST_TOO_LARGE.formatted(settings.maxRequest())));
		}
		if (admission.apply(venue) != null) {
			drop(venue);
			return failed(Ending.NOT_REACHED, NOT_CONNECTED);
		}
		Call call = new Call(venue, request, size);
		List<Runnable> after = new ArrayList<>();
		synchronized (this) {
			Peer peer = peers.get(venue);
			if (closed || peer == null) return failed(Ending.NOT_REACHED, NOT_CONNECTED);
			if (peer.calls.size() >= settings.maxCalls()) return CompletableFuture.failedFuture(new RateLimitException(TOO_MANY_CALLS, 1));
			if (held + size > settings.maxHeld()) return failed(Ending.NOT_REACHED, RELAY_FULL);
			held += size;
			call.peer = peer;
			peer.calls.add(call);
			calls.put(call.id, call);
			call.limit = clock.schedule(settings.callMillis(), () -> timeOut(call));
			if (peer.link != null) peer.link.hand(call, after);
		}
		run(after);
		return call.result;
	}

	private static CompletableFuture<RelayAnswer> failed(Ending ending, String reason) {
		return CompletableFuture.failedFuture(new RelayException(ending, reason));
	}

	/** Closes a venue's link, if it has one, and ends its calls. It may open another if it is still admitted. */
	public void drop(AString venue) {
		change(after -> {
			Peer peer = peers.get(venue);
			if (peer != null) forget(peer, RelayWire.DROPPED, DROPPING, after);
			for (Call call : List.copyOf(calls.values())) if (call.venue.equals(venue)) lose(call, after);
		});
	}

	/** Ends every call and closes every link. */
	@Override
	public void close() {
		change(after -> {
			closed = true;
			for (Peer peer : List.copyOf(peers.values())) forget(peer, RelayWire.STOPPING, STOPPING, after);
			for (Call call : List.copyOf(calls.values())) lose(call, after);
		});
	}

	// ========== State ==========

	/** A private venue with a link, or one it is expected to open again. */
	private static final class Peer {
		final AString venue;
		/** Its link, or null while it is expected back. */
		Link link;
		Future<?> forgetting;
		/** In the order they came: those no link has taken are the ones with none. */
		final Set<Call> calls = new LinkedHashSet<>();

		Peer(AString venue) { this.venue = venue; }
	}

	private static final class Call {
		final AString id = Strings.create(UUID.randomUUID().toString());
		final AString venue;
		final RelayRequest request;
		final CompletableFuture<RelayAnswer> result = new CompletableFuture<>();
		Peer peer;
		Future<?> limit;
		/** What it holds: its request, and its answer so far. */
		long bytes;
		/** The link it is going down, or went down. */
		Link link;
		/** Whether the private venue may have the whole of it. */
		boolean handed;
		RelayWire.Arriving answer;

		Call(AString venue, RelayRequest request, long bytes) {
			this.venue = venue;
			this.request = request;
			this.bytes = bytes;
		}
	}

	/** Changes the state, then does outside the lock what follows from it. */
	private void change(Consumer<List<Runnable>> change) {
		List<Runnable> after = new ArrayList<>();
		synchronized (this) { change.accept(after); }
		run(after);
	}

	private void run(List<Runnable> after) {
		after.forEach(Runnable::run);
		changed.run();
	}

	/** Whether a call is still to be sent: one step with noting that it may now run, so one that has ended never does. */
	private synchronized boolean handing(Call call, boolean last) {
		if (!calls.containsKey(call.id)) return false;
		if (last) call.handed = true;
		return true;
	}

	// These are called holding this, and add to after what is to be done without it

	private boolean remove(Call call) {
		if (!calls.remove(call.id, call)) return false;
		call.limit.cancel(false);
		call.peer.calls.remove(call);
		held -= call.bytes;
		return true;
	}

	private void end(Call call, Ending ending, String reason, List<Runnable> after) {
		if (!remove(call)) return;
		after.add(() -> call.result.completeExceptionally(new RelayException(ending, reason)));
		log.debug("Relay call {} to {}: {}", call.id, call.venue, ending);
		renewIfIdle(call.peer, after);
	}

	/** Ends a call whose link has gone. */
	private void lose(Call call, List<Runnable> after) {
		if (call.handed) end(call, Ending.LOST, LINK_LOST, after);
		else end(call, Ending.NOT_REACHED, NOT_CONNECTED, after);
	}

	private void timeOut(Call call) {
		change(after -> {
			if (call.handed) end(call, Ending.TIMED_OUT, TIMED_OUT, after);
			else end(call, Ending.NOT_REACHED, NOT_CONNECTED, after);
		});
	}

	/** The venue has gone. A call an earlier poll took may still be answered, as its answer comes by itself. */
	private void forget(Peer peer, int code, String reason, List<Runnable> after) {
		if (!peers.remove(peer.venue, peer)) return;
		if (peer.forgetting != null) peer.forgetting.cancel(false);
		Link link = peer.link;
		peer.link = null;
		for (Call call : List.copyOf(peer.calls)) {
			if (!call.handed || !(call.link instanceof PollLink)) lose(call, after);
		}
		if (link != null) after.add(() -> link.close(code, reason));
	}

	/** The venue has no link for now: it is forgotten unless it opens one soon. */
	private void expectBack(Peer peer) {
		if (peer.forgetting != null) peer.forgetting.cancel(false);
		peer.forgetting = clock.schedule(settings.reconnectMillis(), () -> change(after -> {
			if (peer.link != null && peer.link.isOpen()) return;
			forget(peer, RelayWire.STOPPING, STOPPING, after);
		}));
	}

	/** Makes a link its venue's, in place of any before it, and hands it the calls that were waiting. */
	private void take(Link link, List<Runnable> after) {
		if (closed) {
			after.add(() -> link.close(RelayWire.STOPPING, STOPPING));
			return;
		}
		Peer peer = peers.computeIfAbsent(link.venue, Peer::new);
		Link before = peer.link;
		peer.link = link;
		if (before != null) after.add(() -> before.close(RelayWire.REPLACED, REPLACING));
		for (Call call : List.copyOf(peer.calls)) {
			// What this process took from a poll it can still answer; what any other link had, nobody can
			if (call.link != null && !(call.link instanceof PollLink && call.link.process.equals(link.process))) lose(call, after);
		}
		if (peer.forgetting != null) peer.forgetting.cancel(false);
		// A poll takes all of them at once, itself
		if (link instanceof SocketLink) for (Call call : List.copyOf(peer.calls)) {
			if (call.link == null) link.hand(call, after);
		}
	}

	private void renewIfIdle(Peer peer, List<Runnable> after) {
		if (!(peer.link instanceof SocketLink link) || !link.old) return;
		for (Call call : peer.calls) if (call.link == link) return;
		renew(peer, link, after);
	}

	private void renew(Peer peer, SocketLink link, List<Runnable> after) {
		peer.link = null; // so a call that comes now waits for the next
		expectBack(peer);
		for (Call call : List.copyOf(peer.calls)) if (call.link == link) lose(call, after);
		after.add(() -> link.close(RelayWire.RENEW, RENEWING));
	}

	/** Adds a piece of an answer to its call. */
	private void answered(Call call, AMap<AString, ACell> piece, List<Runnable> after) {
		if (call.answer == null) call.answer = new RelayWire.Arriving(piece);
		long before = call.answer.bytes();
		boolean whole = call.answer.add(piece);
		long added = call.answer.bytes() - before;
		call.bytes += added;
		held += added;
		if (call.answer.bytes() > settings.maxAnswer()) {
			end(call, Ending.LOST, ANSWER_TOO_LARGE, after);
		} else if (whole) {
			RelayAnswer answer = RelayWire.answer(call.answer.head, call.answer.body());
			if (!remove(call)) return;
			after.add(() -> call.result.complete(answer));
			log.debug("Relay call {} to {}: answered {}", call.id, call.venue, answer.status());
			renewIfIdle(call.peer, after);
		} else if (held > settings.maxHeld()) {
			end(call, Ending.LOST, ANSWER_NOT_CARRIED, after);
		}
	}

	// ========== Links ==========

	private abstract class Link {
		final AString venue;
		final String process;

		Link(AString venue, String process) {
			this.venue = venue;
			this.process = process;
		}

		/** Takes a call if it can now; one it does not take waits. Holding the server's lock. */
		abstract void hand(Call call, List<Runnable> after);

		abstract boolean isOpen();

		abstract void close(int code, String reason);
	}

	/** A link over one WebSocket. It is its venue's once both sides have said they are ready. */
	private final class SocketLink extends Link implements SocketListener {
		private volatile SocketConnection connection;
		private final List<Future<?>> timers = new ArrayList<>();
		private boolean taken;
		boolean old;

		SocketLink(AString venue, String process) { super(venue, process); }

		@Override public void opened(SocketConnection opened) {
			connection = opened;
			synchronized (RelayServer.this) {
				timers.add(clock.schedule(RelayWire.SETTLE_MILLIS, () -> {
					synchronized (RelayServer.this) { if (taken) return; }
					close(RelayWire.NOT_READY, WAITED);
				}));
			}
			opened.send(RelayWire.print(RelayWire.ready()));
		}

		@Override public CompletionStage<?> message(SocketConnection from, String text) {
			AMap<AString, ACell> message = RelayWire.parse(text);
			if (RelayWire.isReady(message)) {
				change(this::ready);
				return null;
			}
			AString id = RelayWire.id(message);
			change(after -> {
				Call call = calls.get(id);
				if (call != null && call.link == this && call.handed) answered(call, message, after);
			});
			return null;
		}

		private void ready(List<Runnable> after) {
			if (taken || !isOpen()) return;
			taken = true;
			take(this, after);
			timers.add(clock.schedule(settings.checkMillis(), this::check));
			timers.add(clock.schedule(settings.maxAgeMillis(), () -> change(then -> {
				old = true;
				Peer peer = peers.get(venue);
				if (peer == null || peer.link != this) return;
				timers.add(clock.schedule(RENEW_WITHIN_MILLIS, () -> change(last -> {
					if (peer.link == this) renew(peer, this, last);
				})));
				renewIfIdle(peer, then);
			})));
		}

		private void check() {
			synchronized (RelayServer.this) {
				Peer peer = peers.get(venue);
				if (peer == null || peer.link != this) return;
			}
			if (admission.apply(venue) != null) {
				drop(venue);
				return;
			}
			synchronized (RelayServer.this) {
				if (isOpen()) timers.add(clock.schedule(settings.checkMillis(), this::check));
			}
		}

		@Override void hand(Call call, List<Runnable> after) {
			if (!isOpen()) return;
			call.link = this;
			after.add(() -> RelayWire.send(connection, call.id, RelayWire.head(call.request), call.request.body(), last -> handing(call, last))
				.exceptionally(failure -> {
					change(then -> lose(call, then));
					return null;
				}));
		}

		@Override boolean isOpen() { return connection != null && connection.isOpen(); }

		@Override void close(int code, String reason) { connection.close(code, reason); }

		@Override public void closed(SocketEnd end) {
			change(after -> {
				for (Future<?> timer : timers) timer.cancel(false);
				Peer peer = peers.get(venue);
				if (peer != null && peer.link == this) {
					peer.link = null;
					// A venue that closes normally has gone; any other end may be a line that failed
					boolean leaving = end.kind() == SocketEnd.Kind.CLOSED && end.code() == SocketEnd.NORMAL;
					if (leaving) forget(peer, RelayWire.STOPPING, STOPPING, after);
					else expectBack(peer);
				}
				for (Call call : List.copyOf(calls.values())) if (call.link == this) lose(call, after);
			});
		}
	}

	/** A link by polls: open while one waits, and for a moment after each. */
	private final class PollLink extends Link {
		final LongPoll<AVector<ACell>> poll = new LongPoll<>(Vectors.empty());

		PollLink(AString venue, String process) { super(venue, process); }

		@Override void hand(Call call, List<Runnable> after) {
			if (poll.offer(Vectors.of(message(call)))) handed(call);
		}

		void handed(Call call) {
			call.link = this;
			call.handed = true;
		}

		AMap<AString, ACell> message(Call call) {
			return RelayWire.whole(call.id, RelayWire.head(call.request), call.request.body());
		}

		@Override boolean isOpen() { return poll.isWaiting(); }

		@Override void close(int code, String reason) { poll.end(); }
	}

	// ========== The route ==========

	/** Answers a request that may not have a link, and returns false. */
	private boolean admitted(Context ctx) {
		AString venue = AuthMiddleware.getAuthenticatedIdentity(ctx);
		if (venue == null) return refuse(ctx, 401, SIGN_IN);
		String process = ctx.header(RelayWire.PROCESS);
		if (process == null || !RelayWire.PROCESS_FORM.matcher(process).matches()) return refuse(ctx, 400, NO_PROCESS);
		String reason = admission.apply(venue);
		return reason == null || refuse(ctx, 403, reason);
	}

	private static boolean refuse(Context ctx, int status, String reason) {
		ApiErrors.write(ctx, status, reason);
		return false;
	}

	/** A post is a poll for calls, or brings the answer to one. */
	private void post(Context ctx) throws IOException {
		if (!admitted(ctx)) return;
		byte[] body = ctx.req().getInputStream().readNBytes(settings.maxPost() + 1);
		if (body.length > settings.maxPost()) {
			refuse(ctx, 413, POST_TOO_LARGE);
			return;
		}
		AString venue = AuthMiddleware.getAuthenticatedIdentity(ctx);
		String process = ctx.header(RelayWire.PROCESS);
		AMap<AString, ACell> message;
		try {
			message = RelayWire.parse(new String(body, StandardCharsets.UTF_8));
			if (!RelayWire.VERSION.equals(message.get(Fields.VERSION))) throw new InvalidInputException(RelayWire.MALFORMED);
			AMap<AString, ACell> answer = RT.ensureMap(message.get(Fields.ANSWER));
			if (answer != null) {
				if (take(venue, process, answer)) ctx.status(204);
				else refuse(ctx, 404, NOT_WAITING);
				return;
			}
		} catch (InvalidInputException e) {
			refuse(ctx, 400, e.getMessage());
			return;
		}
		synchronized (this) {
			if (closed) {
				refuse(ctx, 503, STOPPING);
				return;
			}
		}
		CompletableFuture<AVector<ACell>> calls = poll(venue, process, CVMBool.TRUE.equals(message.get(Fields.FRESH)),
			CVMBool.TRUE.equals(message.get(Fields.LEAVING)), message.get(Fields.WAIT) instanceof CVMLong wait ? wait.longValue() : Long.MAX_VALUE);
		if (calls == null) {
			refuse(ctx, 409, DISPLACED);
			return;
		}
		ctx.future(() -> calls.thenAccept(ready -> ctx.contentType("application/json").result(RelayWire.print(Maps.of(Fields.CALLS, ready)))));
	}

	/** Takes the answer to a call this process had from a poll; false when there is no such call. */
	private boolean take(AString venue, String process, AMap<AString, ACell> answer) {
		AString id = RelayWire.id(answer);
		RelayWire.answer(answer, ""); // refuse one out of form before it counts as the answer
		RelayWire.body(answer);
		List<Runnable> after = new ArrayList<>();
		synchronized (this) {
			Call call = calls.get(id);
			if (call == null || !call.handed || !call.venue.equals(venue)) return false;
			if (!(call.link instanceof PollLink link) || !link.process.equals(process)) return false;
			answered(call, answer.dissoc(Fields.MORE), after);
		}
		run(after);
		return true;
	}

	/** The calls waiting now, or those that come while this poll waits; null when another process has the link. */
	private CompletableFuture<AVector<ACell>> poll(AString venue, String process, boolean fresh, boolean leaving, long wait) {
		List<Runnable> after = new ArrayList<>();
		CompletableFuture<AVector<ACell>> answer;
		synchronized (this) {
			Peer peer = peers.get(venue);
			Link link = (peer == null) ? null : peer.link;
			boolean ours = link != null && link.process.equals(process);
			if (leaving) {
				if (ours) forget(peer, RelayWire.STOPPING, STOPPING, after);
				left.put(venue, process);
				clock.schedule(settings.reconnectMillis(), () -> {
					synchronized (this) { left.remove(venue, process); }
				});
				answer = CompletableFuture.completedFuture(Vectors.empty());
			} else if (process.equals(left.get(venue))) {
				// Sent before it said it was leaving, and overtaken by that
				answer = CompletableFuture.completedFuture(Vectors.empty());
			} else if (link != null && !ours && !fresh) {
				return null;
			} else if (closed || (ours && link instanceof SocketLink && link.isOpen())) {
				// Its WebSocket has taken over
				answer = CompletableFuture.completedFuture(Vectors.empty());
			} else {
				answer = poll((ours && link instanceof PollLink poll) ? poll : new PollLink(venue, process), wait, after);
			}
		}
		run(after);
		return answer;
	}

	private CompletableFuture<AVector<ACell>> poll(PollLink link, long wait, List<Runnable> after) {
		CompletableFuture<AVector<ACell>> answer = link.poll.await(Math.clamp(wait, 0, settings.pollMillis()));
		Peer peer = peers.get(link.venue);
		if (peer == null || peer.link != link) take(link, after);
		peer = peers.get(link.venue);
		AVector<ACell> ready = Vectors.empty();
		List<Call> waiting = peer.calls.stream().filter(call -> call.link == null).toList();
		for (Call call : waiting) ready = ready.conj(link.message(call));
		if (!waiting.isEmpty() && link.poll.offer(ready)) waiting.forEach(link::handed);
		Peer polled = peer;
		return answer.whenComplete((calls, failure) -> {
			synchronized (this) {
				if (peers.get(polled.venue) == polled && polled.link == link && !link.poll.isWaiting()) expectBack(polled);
			}
		});
	}
}
