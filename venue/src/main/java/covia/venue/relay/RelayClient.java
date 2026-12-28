package covia.venue.relay;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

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
import covia.adapter.AAdapter;
import covia.api.Fields;
import covia.exception.FaultException;
import covia.exception.InvalidInputException;
import covia.venue.VenueClock;
import covia.venue.socket.SocketClient;
import covia.venue.socket.SocketConnection;
import covia.venue.socket.SocketEnd;
import covia.venue.socket.SocketListener;
import covia.venue.socket.SocketTarget;

/**
 * The private side of a relay (RELAY.md): keeps a link open to a
 * {@link RelayServer} and answers the requests that come down it.
 *
 * <p>It uses a WebSocket, and polls while one cannot be had, trying a WebSocket
 * again from time to time. It asks for its address and headers before each
 * opening and each post, so a credential may be made fresh each time.</p>
 *
 * <p>Nothing can be asked through it but what it was given a function for.</p>
 */
public final class RelayClient implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(RelayClient.class);

	public enum State {
		/** Not started, or closed. */
		OFF,
		/** Opening a link. */
		CONNECTING,
		/** Linked: requests can come. */
		CONNECTED,
		/** It has no link and waits to try again. */
		FAILING
	}

	public static final String UNKNOWN_KIND = "This venue does not take that kind of request through a relay";
	public static final String FAILED = "The venue could not answer the request";
	public static final String ANSWER_TOO_LARGE = "The venue's answer is too large to relay";
	/** What failed, when a function throws something of its own. */
	public static final String ANSWERING = "Answering a relayed %s request";
	private static final String HANDLER = "its handler";

	/** Failed openings in a row before it polls. */
	private static final int FAILURES = 3;
	/** What a poll has beyond the time the relay holds it, and the least an answer has to be posted in. */
	private static final long POST_MILLIS = 15_000;
	/** Refusals that are the relay's answer to this venue, which a poll would get too. */
	private static final Set<Integer> REFUSALS = Set.of(400, 401, 403, 409, 429);

	private final Supplier<SocketTarget> target;
	private final RelaySettings settings;
	private final VenueClock clock;
	private final Map<String, Function<RelayRequest, RelayAnswer>> handlers;
	private final DoubleSupplier random;
	private final String process = UUID.randomUUID().toString();

	// Guarded by this
	private State state = State.OFF;
	private boolean closed;
	private SocketClient socket;
	/** What hears from {@link #socket}. */
	private Link link;
	private Polls polls;
	private Future<?> again;
	private int failures;

	/** Told after each change of state, so a test can wait for one. */
	volatile Runnable changed = () -> {};

	/**
	 * @param target the WebSocket address of the relay's route, with the headers that sign in to it. Asked before each
	 *        opening and each post, on a virtual thread; an exception counts as a failure to connect
	 * @param settings its limits and waits; its socket settings hold the HTTP client used for both WebSocket and poll
	 * @param handlers what answers each kind of request, each call on a virtual thread of its own
	 */
	public RelayClient(Supplier<SocketTarget> target, RelaySettings settings, Map<String, Function<RelayRequest, RelayAnswer>> handlers) {
		this(target, settings, handlers, () -> ThreadLocalRandom.current().nextDouble());
	}

	/** @param random where in a wait's range it falls, from 0 up to 1 */
	RelayClient(Supplier<SocketTarget> target, RelaySettings settings, Map<String, Function<RelayRequest, RelayAnswer>> handlers,
			DoubleSupplier random) {
		this.target = Objects.requireNonNull(target, "target");
		this.settings = Objects.requireNonNull(settings, "settings");
		this.handlers = Map.copyOf(handlers);
		this.random = random;
		this.clock = settings.socket().clock();
	}

	public synchronized State state() { return state; }

	/** Whether it uses polls now rather than a WebSocket. */
	public synchronized boolean polling() { return polls != null; }

	/** Begins connecting. Does nothing once started or closed. */
	public synchronized void start() {
		if (state != State.OFF || closed) return;
		state = State.CONNECTING;
		openSocket();
	}

	/** Closes the link for good, telling the relay that this venue is going, so calls to it are refused at once. */
	@Override
	public void close() {
		SocketClient open;
		Polls polling;
		synchronized (this) {
			if (closed) return;
			closed = true;
			state = State.OFF;
			open = giveUpSocket();
			polling = polls;
			polls = null;
			if (again != null) again.cancel(false);
		}
		if (open != null) open.close();
		if (polling != null) polling.leave();
	}

	// ========== Choosing how to link ==========

	private SocketTarget target() {
		SocketTarget given = target.get();
		Map<String, String> headers = new HashMap<>(given.headers());
		headers.put(RelayWire.PROCESS, process);
		return new SocketTarget(given.uri(), headers, given.protocols());
	}

	/** Holding this. */
	private void openSocket() {
		link = new Link();
		socket = new SocketClient(this::target, settings.socketFor(settings.maxCalls()), link);
		socket.start();
	}

	/** Holding this. The WebSocket client, no longer this relay's, for the caller to close without the lock. */
	private SocketClient giveUpSocket() {
		SocketClient given = socket;
		socket = null;
		link = null;
		return given;
	}

	/** Holding this. Between half the wait and all of it, so that many clients do not come back at once. */
	private void tryAgain() {
		if (again != null) again.cancel(false);
		long wait = settings.againMillis();
		again = clock.schedule(wait / 2 + (long) (random.getAsDouble() * (wait - wait / 2)), () -> {
			synchronized (this) {
				if (closed) return;
				if (polls == null) state = State.CONNECTING;
				openSocket();
			}
		});
	}

	/** A WebSocket carries messages both ways, so it is the link. */
	private void linked(Link by) {
		synchronized (this) {
			if (closed || by != link) return;
			failures = 0;
			state = State.CONNECTED;
			if (polls != null) polls.stop();
			polls = null;
		}
		changed.run();
	}

	private void ended(Link by, SocketEnd end, boolean worked) {
		SocketClient give = null;
		synchronized (this) {
			if (closed || by != link) return;
			boolean refused = end.kind() == SocketEnd.Kind.REFUSED && REFUSALS.contains(end.code());
			failures = (worked || refused) ? 0 : failures + 1;
			if (polls != null) {
				// Polling carries on, and the WebSocket is tried again later
				give = giveUpSocket();
				tryAgain();
			} else if (end.kind() == SocketEnd.Kind.CLOSED && end.code() == RelayWire.REPLACED) {
				state = State.FAILING;
				give = giveUpSocket();
				tryAgain();
			} else if (failures >= FAILURES) {
				give = giveUpSocket();
				polls = new Polls();
				state = State.CONNECTING;
				tryAgain();
				AAdapter.VIRTUAL_EXECUTOR.execute(polls);
			} else {
				state = State.FAILING; // and the socket client tries again
			}
		}
		if (give != null) give.close();
		log.debug("Relay link ended: {}", end);
		changed.run();
	}

	/** Another process took this venue's link: two that answer each other at once would never stop. */
	private void displaced(Polls by) {
		SocketClient give;
		synchronized (this) {
			if (closed || polls != by) return;
			polls = null;
			state = State.FAILING;
			give = giveUpSocket();
			tryAgain();
		}
		if (give != null) give.close();
		changed.run();
	}

	private boolean polling(Polls by, State now) {
		synchronized (this) {
			if (closed || polls != by) return false;
			if (now == State.CONNECTED && state != State.CONNECTED && socket == null) {
				// The relay can be reached again. It may be that, and not a block on WebSockets, that failed them
				if (again != null) again.cancel(false);
				openSocket();
			}
			state = now;
		}
		changed.run();
		return true;
	}

	// ========== Answering ==========

	/** How many requests it is answering. */
	private final AtomicInteger running = new AtomicInteger();

	/** Answers a request on a thread of its own, and passes the answer on. */
	private void answer(RelayRequest request, long bytes, Consumer<RelayAnswer> answered) {
		if (bytes > settings.maxRequest()) {
			answered.accept(RelayAnswer.error(413, RelayServer.REQUEST_TOO_LARGE.formatted(settings.maxRequest())));
			return;
		}
		if (running.incrementAndGet() > settings.maxCalls()) {
			running.decrementAndGet();
			answered.accept(RelayAnswer.error(503, RelayServer.TOO_MANY_CALLS));
			return;
		}
		AAdapter.VIRTUAL_EXECUTOR.execute(() -> {
			RelayAnswer answer;
			try {
				answer = answer(request);
			} finally {
				running.decrementAndGet();
			}
			answered.accept(answer);
		});
	}

	private RelayAnswer answer(RelayRequest request) {
		Function<RelayRequest, RelayAnswer> handler = handlers.get(request.kind());
		if (handler == null) return RelayAnswer.error(501, UNKNOWN_KIND);
		RelayAnswer answer;
		try {
			answer = Objects.requireNonNull(handler.apply(request), "answer");
		} catch (RuntimeException | Error e) {
			FaultException.within(ANSWERING.formatted(request.kind()), HANDLER, e);
			return RelayAnswer.error(500, FAILED);
		}
		return (Strings.create(answer.body()).count() > settings.maxAnswer()) ? RelayAnswer.error(502, ANSWER_TOO_LARGE) : answer;
	}

	/** What comes over one {@link SocketClient}, through all the connections it makes. */
	private final class Link implements SocketListener {
		private RelayWire.Requests requests;
		private Future<?> settling;
		private volatile boolean ready;

		@Override public void opened(SocketConnection connection) {
			requests = new RelayWire.Requests(settings);
			ready = false;
			settling = clock.schedule(RelayWire.SETTLE_MILLIS, () -> { if (!ready) connection.close(); });
		}

		@Override public CompletionStage<?> message(SocketConnection connection, String text) {
			AMap<AString, ACell> message = RelayWire.parse(text);
			if (RelayWire.isReady(message)) {
				ready = true;
				settling.cancel(false);
				connection.send(RelayWire.print(RelayWire.ready()));
				linked(this);
				return null;
			}
			AString id = RelayWire.id(message);
			RelayWire.Arriving whole = requests.add(id, message);
			if (whole == null) return null;
			answer(RelayWire.request(whole.head, whole.body()), whole.bytes(), answer ->
				RelayWire.send(connection, id, RelayWire.head(answer), answer.body(), last -> connection.isOpen())
					.exceptionally(failure -> {
						log.debug("Relay call {}: the link ended before its answer was sent", id);
						return null;
					}));
			return null;
		}

		@Override public void closed(SocketEnd end) {
			if (settling != null) settling.cancel(false);
			boolean worked = ready;
			ready = false;
			ended(this, end, worked);
		}
	}

	// ========== Polling ==========

	/** Polls one after another until it is stopped. */
	private final class Polls implements Runnable {
		private volatile CompletableFuture<?> waiting;
		private volatile boolean stopped;

		@Override public void run() {
			boolean fresh = true;
			long wait = settings.socket().firstRetryMillis();
			while (!stopped) {
				// The first is answered at once, so that this side knows it has the link
				AMap<AString, ACell> poll = Maps.of(Fields.VERSION, RelayWire.VERSION,
					Fields.WAIT, CVMLong.create(fresh ? 0 : settings.pollMillis()));
				if (fresh) poll = poll.assoc(Fields.FRESH, CVMBool.TRUE);
				HttpResponse<String> response = post(poll, settings.pollMillis() + POST_MILLIS);
				if (response != null && response.statusCode() == 409) {
					displaced(this);
					return;
				}
				// Whatever it brought is answered even if this has been stopped meanwhile: the relay has handed it over
				if (response != null && response.statusCode() == 200 && take(response.body())) {
					fresh = false;
					wait = settings.socket().firstRetryMillis();
					if (!polling(this, State.CONNECTED)) return;
					continue;
				}
				if (!polling(this, State.FAILING)) return;
				pause(wait / 2 + (long) (random.getAsDouble() * (wait - wait / 2)));
				wait = Math.min(wait * 2, settings.socket().maxRetryMillis());
			}
		}

		private void pause(long millis) {
			CompletableFuture<Void> over = new CompletableFuture<>();
			waiting = over;
			Future<?> timer = clock.schedule(millis, () -> over.complete(null));
			if (stopped) over.complete(null);
			over.join();
			timer.cancel(false);
		}

		/** Starts answering the calls a poll brought; false when it is not a relay's answer. */
		private boolean take(String brought) {
			try {
				AVector<ACell> calls = RT.ensureVector(RelayWire.parse(brought).get(Fields.CALLS));
				if (calls == null) return false;
				long taken = clock.get().longValue();
				for (ACell given : calls) {
					AMap<AString, ACell> call = RT.ensureMap(given);
					if (call == null) return false;
					AString id = RelayWire.id(call);
					AString body = RelayWire.body(call);
					answer(RelayWire.request(call, body.toString()), body.count(), answer -> reply(id, answer, taken));
				}
				return true;
			} catch (InvalidInputException e) {
				return false;
			}
		}

		/**
		 * Posts an answer, once: if it does not arrive, the relay tells the caller
		 * so when the call's time runs out. It has what is left of that time.
		 *
		 * @param taken when a poll brought the call
		 */
		private void reply(AString id, RelayAnswer answer, long taken) {
			long left = settings.callMillis() - (clock.get().longValue() - taken);
			HttpResponse<String> response = post(answered(id, answer), Math.max(POST_MILLIS, left));
			if (response == null || response.statusCode() != 204) {
				log.debug("Relay call {}: its answer was not taken ({})", id, (response == null) ? "not sent" : response.statusCode());
			}
		}

		private AMap<AString, ACell> answered(AString id, RelayAnswer answer) {
			AMap<AString, ACell> message = Maps.of(Fields.VERSION, RelayWire.VERSION,
				Fields.ANSWER, RelayWire.whole(id, RelayWire.head(answer), answer.body()));
			return (Strings.create(RelayWire.print(message)).count() <= settings.maxPost()) ? message
				: answered(id, RelayAnswer.error(502, ANSWER_TOO_LARGE));
		}

		void stop() {
			stopped = true;
			CompletableFuture<?> current = waiting;
			if (current != null) current.complete(null);
		}

		/** Stops, and tells the relay. */
		void leave() {
			stop();
			AAdapter.VIRTUAL_EXECUTOR.execute(() ->
				post(Maps.of(Fields.VERSION, RelayWire.VERSION, Fields.LEAVING, CVMBool.TRUE), POST_MILLIS));
		}

		/** The relay's response, or null when there was none. */
		private HttpResponse<String> post(AMap<AString, ACell> message, long millis) {
			try {
				SocketTarget to = target();
				// ws to http, and wss to https
				URI address = URI.create("http" + to.uri().toString().substring(2));
				HttpRequest.Builder request = HttpRequest.newBuilder(address)
					.timeout(Duration.ofMillis(millis))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(RelayWire.print(message), StandardCharsets.UTF_8));
				to.headers().forEach(request::header);
				return settings.socket().http().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return null;
			} catch (Exception e) { // it could not be reached, or asked: told by type, as a message may quote a header
				log.debug("Relay post failed: {}", e.getClass().getSimpleName());
				return null;
			}
		}
	}
}
