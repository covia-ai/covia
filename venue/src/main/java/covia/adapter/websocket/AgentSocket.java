package covia.adapter.websocket;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;
import covia.exception.FaultException;
import covia.venue.socket.SocketClient;
import covia.venue.socket.SocketConnection;
import covia.venue.socket.SocketEnd;
import covia.venue.socket.SocketListener;
import covia.venue.socket.SocketSettings;

/**
 * One WebSocket the adapter keeps open for a principal: its connection, the
 * latest messages it received, and what went wrong last. Nothing here is
 * stored; the record it was made from is.
 */
final class AgentSocket implements SocketListener {

	/** The most messages kept for reading; older ones are dropped. */
	static final int MAX_KEPT = 200;
	/** The most characters kept for reading, the latest message always among them. */
	static final int MAX_KEPT_CHARS = 2 << 20;

	private static final String HANDLING = "Handling a WebSocket message";

	private record Received(long id, long time, String text) {}

	final AString owner;
	final AString name;
	final AMap<AString, ACell> record;
	private final WebSocketAdapter adapter;
	private final SocketClient client;
	private final CompletableFuture<Void> tried = new CompletableFuture<>();

	// Guarded by this
	private final ArrayDeque<Received> kept = new ArrayDeque<>();
	private final List<CompletableFuture<Void>> waiting = new ArrayList<>();
	private int keptChars;
	private long last;
	private long dropped;
	private String error;

	AgentSocket(WebSocketAdapter adapter, AString owner, AString name, AMap<AString, ACell> record, SocketSettings settings) {
		this.adapter = adapter;
		this.owner = owner;
		this.name = name;
		this.record = record;
		this.client = new SocketClient(() -> adapter.target(this), settings, this);
	}

	void start() { client.start(); }

	void close() {
		client.close();
		tried.complete(null);
		List<CompletableFuture<Void>> readers;
		synchronized (this) { readers = takeWaiting(); }
		wake(readers);
	}

	/** Completes when the first connection has opened or failed, or it was closed. */
	CompletionStage<Void> tried() { return tried; }

	CompletableFuture<Void> send(String text) { return client.send(text); }

	// ========== What it hears ==========

	@Override public void opened(SocketConnection connection) {
		synchronized (this) { error = null; }
		tried.complete(null);
	}

	@Override public void closed(SocketEnd end) {
		synchronized (this) { error = end.reason(); }
		tried.complete(null);
	}

	/** Nothing more is read until the message has been handled, so a fast sender waits for its handler. */
	@Override public CompletionStage<?> message(SocketConnection connection, String text) {
		long time = adapter.now();
		long id;
		List<CompletableFuture<Void>> readers;
		synchronized (this) {
			// Rising across a restart too, so a reader's place still holds
			id = last = Math.max(last + 1, time);
			kept.add(new Received(id, time, text));
			keptChars += text.length();
			while (kept.size() > MAX_KEPT || (keptChars > MAX_KEPT_CHARS && kept.size() > 1)) {
				Received oldest = kept.poll();
				keptChars -= oldest.text().length();
				dropped = oldest.id();
			}
			// With the message, so that a reader who has it already is not woken for it when waiting for the next
			readers = takeWaiting();
		}
		wake(readers);
		if (client.state() == SocketClient.State.CLOSED) return null;
		CompletionStage<?> handled;
		try {
			handled = adapter.handle(this, id, time, text);
		} catch (RuntimeException e) {
			failed(e);
			return null;
		}
		return (handled == null) ? null : handled.handle((done, failure) -> {
			if (failure != null) failed(failure);
			return null;
		});
	}

	/** A message that could not be handled leaves the socket open: it is still there to read. */
	private synchronized void failed(Throwable failure) {
		Throwable cause = (failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null)
			? failure.getCause() : failure;
		error = FaultException.within(HANDLING, FaultException.ADAPTER.formatted(WebSocketAdapter.NAME), cause).getMessage();
	}

	/** Caller holds this. */
	private List<CompletableFuture<Void>> takeWaiting() {
		List<CompletableFuture<Void>> readers = List.copyOf(waiting);
		waiting.clear();
		return readers;
	}

	/** Caller does not hold this: what a reader does next runs here. */
	private static void wake(List<CompletableFuture<Void>> readers) {
		for (CompletableFuture<Void> reader : readers) reader.complete(null);
	}

	// ========== What its users see ==========

	synchronized long last() { return last; }

	/**
	 * The messages after {@code after}, the oldest first, as soon as there is
	 * one or {@code waitMillis} has passed.
	 */
	CompletableFuture<ACell> receive(long after, int limit, long waitMillis) {
		CompletableFuture<Void> arrival;
		synchronized (this) {
			if (last > after || waitMillis <= 0 || client.state() == SocketClient.State.CLOSED) {
				return CompletableFuture.completedFuture(read(after, limit));
			}
			arrival = new CompletableFuture<>();
			waiting.add(arrival);
		}
		return arrival.completeOnTimeout(null, waitMillis, TimeUnit.MILLISECONDS).thenApply(done -> {
			synchronized (this) {
				waiting.remove(arrival);
				return read(after, limit);
			}
		});
	}

	/** Caller holds this. */
	private ACell read(long after, int limit) {
		AVector<ACell> messages = Vectors.empty();
		long place = after;
		for (Received message : kept) {
			if (message.id() <= after) continue;
			if (messages.count() == limit) break;
			messages = messages.conj(Maps.of(Fields.ID, CVMLong.create(message.id()), WebSocketAdapter.K_TIME,
				CVMLong.create(message.time()), Fields.TEXT, Strings.create(message.text())));
			place = message.id();
		}
		AMap<AString, ACell> result = Maps.of(Fields.MESSAGES, messages, WebSocketAdapter.K_LAST, CVMLong.create(place),
			WebSocketAdapter.K_MORE, CVMBool.of(last > place), WebSocketAdapter.K_STATE, state());
		return (dropped > after) ? result.assoc(WebSocketAdapter.K_MISSED, CVMBool.TRUE) : result;
	}

	private AString state() {
		return Strings.create(client.state().name().toLowerCase(java.util.Locale.ROOT));
	}

	/** Its state as {@code list} and {@code connect} show it. */
	synchronized AMap<AString, ACell> status() {
		AMap<AString, ACell> status = WebSocketAdapter.view(name, record)
			.assoc(WebSocketAdapter.K_STATE, state()).assoc(WebSocketAdapter.K_LAST, CVMLong.create(last));
		return (error == null) ? status : status.assoc(Fields.ERROR, Strings.create(error));
	}
}
