package covia.venue.relay;

import static covia.venue.socket.TestPeers.take;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.exception.RateLimitException;
import covia.venue.TestSignal;
import covia.venue.auth.VenueAuthenticator;
import covia.venue.relay.RelayClient.State;
import covia.venue.relay.RelayException.Ending;
import covia.venue.socket.ManualClock;
import covia.venue.socket.SocketConnection;
import covia.venue.socket.SocketEnd;
import covia.venue.socket.SocketListener;
import covia.venue.socket.SocketSettings;
import covia.venue.socket.SocketTarget;
import covia.venue.socket.TestPeers;
import io.javalin.Javalin;
import io.javalin.http.Context;

/** Both sides of a relay over a real server on loopback, each on a clock the test moves. */
class RelayTest {

	private static final String PATH = "/link", SILENT = "/silent", VENUE_HEADER = "X-Venue";
	private static final AString VENUE = Strings.create("did:key:venue");
	private static final String GONE = "No longer a member";
	private static final long LONG = 1_000_000_000_000L, RETRY = 1_000;

	private static final RelayRequest ASK = new RelayRequest("mcp", "POST", Map.of("Content-Type", "application/json"), "question");
	private static final RelayAnswer YES = new RelayAnswer(200, Map.of("X-From", "private"), "answer");

	private final ManualClock serverClock = new ManualClock(), clientClock = new ManualClock();
	private final TestSignal changes = new TestSignal();
	private final List<RelayClient> clients = new ArrayList<>();
	private final List<Peer> peers = new ArrayList<>();
	private final BlockingQueue<RelayRequest> asked = new LinkedBlockingQueue<>();
	private final AtomicInteger opened = new AtomicInteger();
	private final TestSignal openings = new TestSignal();
	private static final HttpClient HTTP = HttpClient.newHttpClient();

	/** Pings and checks far off, so each test's clock moves only what it is about. */
	private RelaySettings settings = RelaySettings.DEFAULT.withChecks(LONG, LONG);
	private volatile String refusal;
	/** What a WebSocket opening is refused with, as by a proxy that does not pass them, or 0 for none. */
	private volatile int blocked;
	/** Whether the whole server is away, as while it restarts. */
	private volatile boolean away;
	private volatile Function<RelayRequest, RelayAnswer> handler = request -> YES;
	/** What a handler a test holds waits for. */
	private final CompletableFuture<Void> release = new CompletableFuture<>();
	private RelayServer relay;
	private Javalin app;

	@BeforeEach void start() {
		relay = new RelayServer(settings.withSocket(socket(serverClock)), venue -> refusal);
		relay.changed = changes::signal;
		app = TestPeers.serve(config -> {
			config.routes.before(PATH, ctx -> {
				if (away) {
					ctx.status(503);
					ctx.skipRemainingHandlers();
				} else {
					signIn(ctx);
				}
			});
			config.routes.wsBeforeUpgrade(PATH, ctx -> {
				opened.incrementAndGet();
				openings.signal();
				if (blocked == 0 && !away) {
					signIn(ctx);
				} else {
					ctx.status(away ? 503 : blocked);
					ctx.skipRemainingHandlers();
				}
			});
			relay.register(config.routes, PATH);
			// A proxy that lets a WebSocket open and passes nothing through it
			config.routes.ws(SILENT, ws -> {});
			config.routes.post(SILENT, ctx -> ctx.status(500));
		});
	}

	/** Starts again with other settings. */
	private void serve(RelaySettings with) {
		app.stop();
		settings = with;
		start();
	}

	@AfterEach void stop() {
		release.complete(null);
		clients.forEach(RelayClient::close);
		peers.forEach(Peer::breakOff);
		relay.close();
		app.stop();
	}

	private static SocketSettings socket(ManualClock clock) {
		return SocketSettings.DEFAULT.withClock(clock).withPing(LONG).withRetry(RETRY, RETRY);
	}

	private static void signIn(Context ctx) {
		String venue = ctx.header(VENUE_HEADER);
		if (venue != null) VenueAuthenticator.setRequestIdentity(ctx, Strings.create(venue), Strings.create(venue));
	}

	private SocketTarget target(String path) {
		return new SocketTarget(URI.create("ws://127.0.0.1:" + app.port() + path), Map.of(VENUE_HEADER, VENUE.toString()));
	}

	private RelayClient client(String path) {
		RelayClient client = new RelayClient(() -> target(path), settings.withSocket(socket(clientClock)), Map.of("mcp", request -> {
			asked.add(request);
			return handler.apply(request);
		}), () -> 1);
		client.changed = changes::signal;
		clients.add(client);
		client.start();
		return client;
	}

	private void awaitState(RelayClient client, State state) {
		changes.await("the client to be " + state, () -> client.state() == state);
	}

	private void awaitLink() { changes.await("the link", () -> relay.process(VENUE) != null); }

	private void awaitTimer(long delay) { clientClock.awaitTimer(delay, delay); }

	/** Waits for the client to be waiting before it opens a WebSocket again, then lets that time pass. */
	private void retry() throws Exception {
		clientClock.awaitTimer(RETRY / 2, RETRY);
		clientClock.advance(RETRY);
	}

	/** A client whose WebSocket the relay has. */
	private RelayClient linked() {
		RelayClient client = client(PATH);
		awaitState(client, State.CONNECTED);
		awaitLink();
		return client;
	}

	/** A client that has fallen back to polls. */
	private RelayClient polling() throws Exception {
		blocked = 502;
		RelayClient client = client(PATH);
		for (int opening = 1; opening < 3; opening++) {
			retry();
		}
		changes.await("polling", client::polling);
		awaitLink();
		// Once polls work it tries a WebSocket at once, and then not for a while
		openings.await("a fourth opening", () -> opened.get() == 4);
		awaitTimer(settings.againMillis());
		return client;
	}

	private void holdAnswers() {
		handler = request -> {
			release.join();
			return YES;
		};
	}

	private static RelayRequest ask(String body) { return new RelayRequest("mcp", "POST", Map.of(), body); }

	private CompletableFuture<RelayAnswer> call() { return relay.call(VENUE, ASK); }

	private static <T> T get(CompletableFuture<T> future) throws Exception { return future.get(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS); }

	private static Throwable failure(CompletableFuture<?> future) {
		return assertThrows(ExecutionException.class, () -> future.get(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS)).getCause();
	}

	private static Ending ending(CompletableFuture<?> future) {
		return assertInstanceOf(RelayException.class, failure(future)).ending();
	}

	// ---- carrying ----

	@Test void carriesARequestAndItsAnswer() throws Exception {
		RelayClient client = linked();
		assertEquals(YES, get(call()));
		assertEquals(ASK, take(asked));
		assertFalse(client.polling());
	}

	@Test void carriesThemByPollWhereNoWebSocketOpens() throws Exception {
		RelayClient client = polling();
		for (int i = 0; i < 3; i++) {
			assertEquals(YES, get(call()));
			assertEquals(ASK, take(asked));
		}
		assertTrue(client.polling());
		assertEquals(State.CONNECTED, client.state());
	}

	/** Larger than any one message, with characters that take several bytes, pairs of them, and escapes. */
	private static String large(int characters) {
		String some = "plain \"quoted\" \\ \n\u0001 \u00e9\u20ac \ud83d\ude00 ";
		return some.repeat(characters / some.length());
	}

	@Test void carriesLargeBodiesWhole() throws Exception {
		RelayRequest request = ask(large(700_000));
		handler = asked -> new RelayAnswer(200, Map.of(), large(2_500_000));
		linked();
		assertEquals(large(2_500_000), get(relay.call(VENUE, request)).body());
		assertEquals(request, take(asked));
	}

	@Test void carriesLargeBodiesWholeByPoll() throws Exception {
		RelayRequest request = ask(large(700_000));
		handler = asked -> new RelayAnswer(200, Map.of(), large(2_500_000));
		polling();
		assertEquals(large(2_500_000), get(relay.call(VENUE, request)).body());
		assertEquals(request, take(asked));
	}

	@Test void carriesSeveralAtOnceInAnyOrder() throws Exception {
		handler = request -> {
			if (request.body().equals("slow")) release.join();
			return new RelayAnswer(200, Map.of(), request.body());
		};
		linked();
		CompletableFuture<RelayAnswer> first = relay.call(VENUE, ask("slow"));
		for (int i = 0; i < 5; i++) assertEquals("quick" + i, get(relay.call(VENUE, ask("quick" + i))).body());
		assertFalse(first.isDone());
		release.complete(null);
		assertEquals("slow", get(first).body());
	}

	@Test void aKindTheVenueDoesNotTakeIsAnsweredSo() throws Exception {
		linked();
		assertEquals(501, get(relay.call(VENUE, new RelayRequest("other", "POST", Map.of(), ""))).status());
		assertTrue(asked.isEmpty());
	}

	// ---- how calls end ----

	@Test void aVenueThatNeverConnectedIsNotReached() {
		assertEquals(Ending.NOT_REACHED, ending(call()));
	}

	@Test void aVenueThatLeavesIsNotReachedAndItsCallIsLost() throws Exception {
		holdAnswers();
		RelayClient client = linked();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		client.close();
		assertEquals(Ending.LOST, ending(running));
		assertEquals(Ending.NOT_REACHED, ending(call()));
		assertEquals(State.OFF, client.state());
	}

	@Test void aPollingVenueThatLeavesIsNotReachedButAnswersWhatItTook() throws Exception {
		holdAnswers();
		RelayClient client = polling();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		client.close();
		changes.await("leaving", () -> !relay.connected(VENUE));
		assertEquals(Ending.NOT_REACHED, ending(call()));
		release.complete(null);
		assertEquals(YES, get(running));
	}

	@Test void aPollOvertakenByItsVenueLeavingTakesNoLink() throws Exception {
		assertEquals(200, poll("process-1", Maps.of(Fields.FRESH, CVMBool.TRUE, Fields.WAIT, 0)));
		assertTrue(relay.connected(VENUE));
		assertEquals(200, poll("process-1", Maps.of(Fields.LEAVING, CVMBool.TRUE)));
		assertFalse(relay.connected(VENUE));
		assertEquals(200, poll("process-1", Maps.of(Fields.WAIT, 0)));
		assertFalse(relay.connected(VENUE));
		// The venue started again is another process
		assertEquals(200, poll("process-2", Maps.of(Fields.FRESH, CVMBool.TRUE, Fields.WAIT, 0)));
		assertTrue(relay.connected(VENUE));
	}

	/** The status of a poll posted by {@code process}, with these fields. */
	private int poll(String process, AMap<AString, ACell> fields) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + PATH))
			.header(VENUE_HEADER, VENUE.toString()).header(RelayWire.PROCESS, process)
			.POST(HttpRequest.BodyPublishers.ofString(RelayWire.print(fields.assoc(Fields.VERSION, RelayWire.VERSION)))).build();
		return HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
	}

	@Test void aCallWithoutAnAnswerTimesOut() throws Exception {
		holdAnswers();
		linked();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		serverClock.advance(settings.callMillis());
		RelayException ended = assertInstanceOf(RelayException.class, failure(running));
		assertEquals(Ending.TIMED_OUT, ended.ending());
		assertTrue(ended.mayHaveRun());
		// Its late answer belongs to nobody, and the link carries on
		release.complete(null);
		assertEquals(YES, get(call()));
	}

	@Test void aCallWaitsForAVenueThatIsReconnecting() throws Exception {
		new Peer("process-1").ready().breakOff();
		changes.await("the end", () -> relay.process(VENUE) == null);
		CompletableFuture<RelayAnswer> waiting = call();
		Peer again = new Peer("process-1").ready();
		again.answer(take(again.requests), "again", false);
		assertEquals("again", get(waiting).body());
	}

	@Test void aCallWaitsNoLongerThanTheReconnectTime() throws Exception {
		Peer peer = new Peer("process-1").ready();
		CompletableFuture<RelayAnswer> running = call();
		take(peer.requests);
		peer.breakOff();
		assertEquals(Ending.LOST, ending(running));
		// The send may fail before the relay learns that the link has ended, which starts the time
		changes.await("the end", () -> relay.process(VENUE) == null);
		CompletableFuture<RelayAnswer> waiting = call();
		serverClock.advance(settings.reconnectMillis());
		assertEquals(Ending.NOT_REACHED, ending(waiting));
		assertFalse(relay.connected(VENUE));
	}

	@Test void anAnswerWithAPieceMissingIsNeverPassedOn() throws Exception {
		Peer peer = new Peer("process-1").ready();
		CompletableFuture<RelayAnswer> running = call();
		peer.answer(take(peer.requests), "half", true);
		peer.breakOff();
		assertEquals(Ending.LOST, ending(running));
	}

	@Test void anAnswerByAnotherWayThanItsCallIsNotTaken() throws Exception {
		Peer peer = new Peer("process-1").ready();
		CompletableFuture<RelayAnswer> running = call();
		AString id = take(peer.requests);
		assertEquals(404, post("process-1", RelayWire.print(Maps.of(Fields.VERSION, RelayWire.VERSION,
			Fields.ANSWER, RelayWire.whole(id, RelayWire.head(YES), "forged")))));
		peer.answer(id, "real", false);
		assertEquals("real", get(running).body());
	}

	@Test void closingTheRelayEndsEverything() throws Exception {
		holdAnswers();
		linked();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		relay.close();
		assertEquals(Ending.LOST, ending(running));
		assertEquals(Ending.NOT_REACHED, ending(call()));
	}

	/** A call that ended before its request was whole is one the venue never runs, so its caller can make it again. */
	@Test void aRequestCutPartWayIsNeverRun() throws Exception {
		int tooMuchToBuffer = 20_000_000;
		serve(settings.withSizes(tooMuchToBuffer, 1_000, 2_000));
		Peer peer = new Peer("process-1").ready();
		peer.reading = new CompletableFuture<>();
		CompletableFuture<RelayAnswer> cut = relay.call(VENUE, ask("x".repeat(tooMuchToBuffer)));
		take(peer.pieces);
		serverClock.advance(settings.callMillis());
		assertEquals(Ending.NOT_REACHED, ending(cut));

		peer.reading.complete(null);
		CompletableFuture<RelayAnswer> next = call();
		peer.answer(take(peer.requests), "next", false);
		assertEquals("next", get(next).body());
		assertTrue(peer.requests.isEmpty());
	}

	// ---- limits ----

	@Test void limitsRefuseACallBeforeItIsSent() throws Exception {
		serve(settings.withSizes(10, 10, 1_000).withCalls(1, 1_000, 60_000));
		holdAnswers();
		linked();
		assertInstanceOf(InvalidInputException.class, failure(relay.call(VENUE, ask("x".repeat(11)))));
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		assertInstanceOf(RateLimitException.class, failure(call()));
		release.complete(null);
		assertEquals(YES, get(running));
		assertEquals(YES, get(call()));
	}

	@Test void theRelayHoldsNoMoreThanItsCeilingForAllVenues() throws Exception {
		serve(settings.withCalls(8, 15, 60_000));
		holdAnswers();
		linked();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		RelayException full = assertInstanceOf(RelayException.class, failure(call()));
		assertEquals(Ending.NOT_REACHED, full.ending());
		assertEquals(RelayServer.RELAY_FULL, full.getMessage());
		release.complete(null);
		assertEquals(YES, get(running));
		assertEquals(YES, get(call()));
	}

	@Test void aVenueReplacesAnAnswerTooLargeToCarry() throws Exception {
		serve(settings.withSizes(100, 1_000, 2_000));
		handler = request -> new RelayAnswer(200, Map.of(), "x".repeat(1_001));
		linked();
		assertEquals(502, get(call()).status());
	}

	@Test void anAnswerTooLargeIsLost() throws Exception {
		serve(settings.withSizes(100, 10, 1_000));
		Peer peer = new Peer("process-1").ready();
		CompletableFuture<RelayAnswer> running = call();
		peer.answer(take(peer.requests), "x".repeat(11), false);
		RelayException lost = assertInstanceOf(RelayException.class, failure(running));
		assertEquals(Ending.LOST, lost.ending());
		assertEquals(RelayServer.ANSWER_TOO_LARGE, lost.getMessage());
	}

	@Test void anAnswerTooLargeForAPostIsReplaced() throws Exception {
		serve(settings.withSizes(1_000, 1_000, 500));
		handler = request -> new RelayAnswer(200, Map.of(), "\"".repeat(400));
		polling();
		assertEquals(502, get(call()).status());
	}

	// ---- who may have a link ----

	@Test void aVenueThatIsNotAdmittedGetsNoLinkAndDoesNotPoll() throws Exception {
		refusal = GONE;
		RelayClient client = client(PATH);
		for (int i = 1; i <= 4; i++) {
			awaitState(client, State.FAILING);
			retry();
		}
		assertFalse(client.polling());
		assertFalse(relay.connected(VENUE));
		assertEquals(403, post("process-1", "{\"version\":1,\"fresh\":true}"));
	}

	@Test void aVenueNoLongerAdmittedLosesItsLinkAtItsNextCall() throws Exception {
		holdAnswers();
		linked();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		refusal = GONE;
		assertEquals(Ending.NOT_REACHED, ending(call()));
		assertEquals(Ending.LOST, ending(running));
		assertFalse(relay.connected(VENUE));
	}

	@Test void aVenueNoLongerAdmittedLosesItsLinkWithoutACall() throws Exception {
		serve(settings.withChecks(LONG, 60_000));
		linked();
		serverClock.advance(60_000);
		assertTrue(relay.connected(VENUE));
		refusal = GONE;
		serverClock.advance(60_000);
		assertFalse(relay.connected(VENUE));
	}

	@Test void aPostThatDoesNotSayWhoseItIsIsRefused() throws Exception {
		HttpRequest.Builder post = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + PATH))
			.POST(HttpRequest.BodyPublishers.ofString("{\"version\":1}"));
		assertEquals(401, HTTP.send(post.build(), HttpResponse.BodyHandlers.discarding()).statusCode());
		assertEquals(400, post("short", "{\"version\":1}"));
		assertEquals(400, post("process-1", "{\"version\":2}"));
		assertEquals(400, post("process-1", "nonsense"));
	}

	// ---- one link at a time ----

	@Test void theNewestLinkWinsAndTheOtherWaitsBeforeItTriesAgain() throws Exception {
		holdAnswers();
		RelayClient first = linked();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		Peer second = new Peer("process-2").ready();
		assertEquals(Ending.LOST, ending(running));
		awaitState(first, State.FAILING);
		awaitTimer(settings.againMillis());
		assertTrue(clientClock.waiting().stream().noneMatch(delay -> delay <= RETRY));

		CompletableFuture<RelayAnswer> next = call();
		second.answer(take(second.requests), "second", false);
		assertEquals("second", get(next).body());
	}

	@Test void aPollerWhoseLinkAnotherProcessTookWaitsToo() throws Exception {
		RelayClient first = polling();
		blocked = 0;
		new Peer("process-2").ready();
		awaitState(first, State.FAILING);
		assertFalse(first.polling());
		awaitTimer(settings.againMillis());
		assertEquals("process-2", relay.process(VENUE));
	}

	@Test void aRestartedProcessEndsTheCallsItsPredecessorPolled() throws Exception {
		holdAnswers();
		polling();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		blocked = 0;
		new Peer("process-2").ready();
		assertEquals(Ending.LOST, ending(running));
	}

	// ---- changing how it is linked ----

	@Test void aWebSocketTakesOverFromPollsWhichStillBringTheirAnswers() throws Exception {
		handler = request -> {
			if (request.body().equals("slow")) release.join();
			return YES;
		};
		RelayClient client = polling();
		CompletableFuture<RelayAnswer> polled = relay.call(VENUE, ask("slow"));
		take(asked);

		// One that fails again leaves it polling
		awaitTimer(settings.againMillis());
		clientClock.advance(settings.againMillis());
		awaitTimer(settings.againMillis());
		assertTrue(client.polling());

		blocked = 0;
		clientClock.advance(settings.againMillis());
		changes.await("the WebSocket", () -> !client.polling());
		assertEquals(State.CONNECTED, client.state());
		assertEquals(YES, get(call()));
		release.complete(null);
		assertEquals(YES, get(polled));
	}

	@Test void aServerThatWasAwayIsLinkedByWebSocketOnceItIsBack() throws Exception {
		away = true;
		RelayClient client = client(PATH);
		for (int opening = 1; opening < 3; opening++) retry();
		changes.await("polling", client::polling);
		awaitState(client, State.FAILING); // its polls fail as well
		away = false;
		retry();
		changes.await("a WebSocket", () -> !client.polling());
		assertEquals(State.CONNECTED, client.state());
		awaitLink();
		assertEquals(YES, get(call()));
	}

	@Test void aPrivateSideThatNeverSaysItIsReadyLosesItsWebSocket() throws Exception {
		Peer peer = new Peer("process-1");
		get(peer.greeted);
		serverClock.advance(RelayWire.SETTLE_MILLIS);
		assertEquals(RelayWire.NOT_READY, get(peer.ended).code());
		assertFalse(relay.connected(VENUE));
	}

	@Test void aWebSocketThatOpensButCarriesNothingCountsAsFailed() throws Exception {
		RelayClient client = client(SILENT);
		for (int opening = 1; opening <= 3; opening++) {
			awaitTimer(RelayWire.SETTLE_MILLIS);
			clientClock.advance(RelayWire.SETTLE_MILLIS);
			if (opening == 3) break;
			retry();
		}
		changes.await("polling", client::polling);
	}

	@Test void anOldLinkIsOpenedAfreshOnceItIsIdle() throws Exception {
		serve(settings.withChecks(1_000_000, LONG).withCalls(8, 1_000, LONG));
		holdAnswers();
		RelayClient client = linked();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		serverClock.advance(1_000_000);
		assertEquals(1, opened.get());
		release.complete(null);
		assertEquals(YES, get(running));

		awaitState(client, State.FAILING);
		assertTrue(relay.connected(VENUE));
		CompletableFuture<RelayAnswer> waiting = call();
		retry();
		assertEquals(YES, get(waiting));
		assertEquals(2, opened.get());
	}

	@Test void anOldLinkThatIsNeverIdleIsStillOpenedAfresh() throws Exception {
		serve(settings.withChecks(1_000_000, LONG).withCalls(8, 1_000, LONG));
		holdAnswers();
		linked();
		CompletableFuture<RelayAnswer> running = call();
		take(asked);
		serverClock.advance(1_000_000);
		assertFalse(running.isDone());
		serverClock.advance(RelayServer.RENEW_WITHIN_MILLIS);
		assertEquals(Ending.LOST, ending(running));
	}

	// ---- a private side played by hand ----

	private int post(String process, String body) throws Exception {
		return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + PATH))
			.header(VENUE_HEADER, VENUE.toString()).header(RelayWire.PROCESS, process)
			.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
	}

	/** A private side that does only what a test tells it to. */
	private final class Peer implements SocketListener {
		/** The requests it has whole. */
		final BlockingQueue<AString> requests = new LinkedBlockingQueue<>();
		final BlockingQueue<AMap<AString, ACell>> pieces = new LinkedBlockingQueue<>();
		/** Until it completes, the next message is not read. */
		volatile CompletableFuture<Void> reading;
		private final RelayWire.Requests arriving = new RelayWire.Requests(settings);
		private final CompletableFuture<Void> greeted = new CompletableFuture<>();
		private final CompletableFuture<SocketEnd> ended = new CompletableFuture<>();
		private final HttpClient own = HttpClient.newHttpClient();
		private final String process;
		private final SocketConnection connection;

		Peer(String process) {
			this.process = process;
			peers.add(this);
			SocketTarget target = target(PATH);
			Map<String, String> headers = new HashMap<>(target.headers());
			headers.put(RelayWire.PROCESS, process);
			connection = SocketConnection.open(new SocketTarget(target.uri(), headers),
				SocketSettings.DEFAULT.withPing(LONG).withHttp(own), this);
		}

		/** Says it is ready, and waits until the relay has its link. */
		Peer ready() throws Exception {
			get(greeted);
			get(connection.send(RelayWire.print(RelayWire.ready())));
			changes.await("the link of " + process, () -> process.equals(relay.process(VENUE)));
			return this;
		}

		void answer(AString id, String body, boolean more) throws Exception {
			AMap<AString, ACell> piece = RelayWire.whole(id, RelayWire.head(YES), body);
			get(connection.send(RelayWire.print(more ? piece.assoc(Fields.MORE, CVMBool.TRUE) : piece)));
		}

		/** Goes without saying so. */
		void breakOff() { own.shutdownNow(); }

		@Override public CompletionStage<?> message(SocketConnection from, String text) {
			AMap<AString, ACell> message = RelayWire.parse(text);
			if (RelayWire.isReady(message)) {
				greeted.complete(null);
				return null;
			}
			AString id = RelayWire.id(message);
			if (arriving.add(id, message) != null) requests.add(id);
			pieces.add(message);
			return reading;
		}

		@Override public void closed(SocketEnd end) {
			ended.complete(end);
			greeted.completeExceptionally(new IllegalStateException(end.reason()));
		}
	}
}
