package covia.venue.socket;

import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import org.eclipse.jetty.websocket.api.exceptions.MessageTooLargeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import covia.adapter.AAdapter;
import covia.exception.FaultException;
import covia.exception.UnavailableException;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;

/**
 * One text WebSocket, opened from here or served to another: pings, silence detection, messages put together
 * up to a size limit, and sends made one at a time. It does not reconnect;
 * {@link SocketClient} does.
 */
public final class SocketConnection implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(SocketConnection.class);

	public static final String REFUSED = "The server refused the WebSocket with HTTP status %d";
	public static final String CLOSED = "The other side closed the WebSocket with code %d";
	public static final String CLOSED_HERE = "Closed";
	public static final String SILENT = "The WebSocket went silent";
	public static final String OVERSIZED = "A WebSocket message exceeds the size limit of %d characters";
	public static final String BINARY = "The other side sent a binary message, and only text is supported";
	public static final String BROKEN = "The WebSocket connection failed: %s";
	/** No detail: the client's own message quotes the header it refuses, which may hold a credential. */
	public static final String NOT_ACCEPTED = "The WebSocket's address, headers or subprotocols are not valid";
	public static final String NOT_OPEN = "The WebSocket is not open";
	public static final String BAD_CODE = "A WebSocket can be closed with code 1000, or 3000 to 4999";
	public static final String BAD_REASON = "The reason for closing a WebSocket may be at most 123 bytes";
	public static final String QUEUE_FULL = "Too much is waiting to be sent on the WebSocket";
	/** What failed, when a listener throws something of its own. */
	public static final String HANDLING = "Handling a WebSocket event";
	private static final String LISTENER = "its listener";

	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
	/** How long the close frame has to be written before the socket is dropped. */
	private static final long CLOSE_MILLIS = 2_000;
	private static final int MAX_REASON = 123;
	/** How many pings it may stay silent through: it ends when the next is due. */
	private static final int SILENT_PINGS = 2;

	private record Outgoing(String text, CompletableFuture<Void> written) {}

	/** Where it was opened to; null for one this side serves. */
	private final SocketTarget target;
	private final SocketSettings settings;
	private final SocketListener listener;
	private final CompletableFuture<Void> opened = new CompletableFuture<>();
	private final CompletableFuture<SocketEnd> ended = new CompletableFuture<>();
	private final AtomicBoolean finished = new AtomicBoolean();

	private volatile WebSocket socket;
	/** Pings sent since the other side was last heard from. Counted, not timed, so a change to the computer's clock means nothing. */
	private final AtomicInteger unheard = new AtomicInteger();
	/** Whether a message is being handled, so nothing more is read, an answered ping included. */
	private volatile boolean held;
	private volatile boolean worked;
	private volatile Future<?> ping;

	/** Guarded by itself: the messages waiting to be sent, the one being written first. */
	private final ArrayDeque<Outgoing> queue = new ArrayDeque<>();
	private long queued;

	SocketConnection(SocketTarget target, SocketSettings settings, SocketListener listener) {
		this.target = Objects.requireNonNull(target, "target");
		this.settings = Objects.requireNonNull(settings, "settings");
		this.listener = Objects.requireNonNull(listener, "listener");
	}

	/** One the other side opened: {@link ServedSocket} brings it what it hears. */
	private SocketConnection(SocketSettings settings, SocketListener listener) {
		this.target = null;
		this.settings = Objects.requireNonNull(settings, "settings");
		this.listener = Objects.requireNonNull(listener, "listener");
	}

	/**
	 * Handles the sockets that others open on a route of the venue as
	 * {@link #open} handles one opened from here, with the same pings, limits and
	 * ordering:
	 *
	 * <pre>{@code
	 * routes.ws(path, ws -> SocketConnection.serve(ws, settings, opening -> listener), roles);
	 * }</pre>
	 *
	 * @param listeners the listener for each socket, given the request that opened it
	 */
	public static void serve(WsConfig ws, SocketSettings settings, Function<WsContext, SocketListener> listeners) {
		ServedSocket.serve(ws, settings, opening -> new SocketConnection(settings, listeners.apply(opening)).new Events());
	}

	/** Starts opening a WebSocket and returns at once: {@link #opened} and {@link #ended} say how it went. */
	public static SocketConnection open(SocketTarget target, SocketSettings settings, SocketListener listener) {
		SocketConnection connection = new SocketConnection(target, settings, listener);
		connection.connect();
		return connection;
	}

	/** Completes once it is open, {@link SocketListener#opened} has returned and its silence counts; fails if it ends first. */
	public CompletionStage<Void> opened() { return opened.minimalCompletionStage(); }

	/** Completes when it ends, however it ends, or when it could not be opened. Never fails. */
	public CompletionStage<SocketEnd> ended() { return ended.minimalCompletionStage(); }

	/** Whether it can carry messages now. */
	public boolean isOpen() { return socket != null && !finished.get(); }

	/** The subprotocol the server chose, or the empty string for none or while it is not open. */
	public String protocol() {
		WebSocket ws = socket;
		return (ws == null) ? "" : ws.getSubprotocol();
	}

	/** Whether the other side has sent a message or answered a ping. */
	boolean worked() { return worked; }

	void connect() {
		try {
			WebSocket.Builder builder = settings.http().newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT);
			target.headers().forEach(builder::header);
			List<String> protocols = target.protocols();
			if (!protocols.isEmpty()) {
				builder.subprotocols(protocols.get(0), protocols.subList(1, protocols.size()).toArray(String[]::new));
			}
			builder.buildAsync(target.uri(), new Events()).whenComplete((ws, failure) -> {
				if (failure != null) end(failed(failure), WebSocket::abort);
			});
		} catch (RuntimeException e) { // an address, header or protocol the client does not accept
			end(failed(e), WebSocket::abort);
		}
	}

	// ========== Sending ==========

	/**
	 * Sends a text message after those already waiting.
	 *
	 * @return completes when it has been written to the socket, which does not
	 *         mean it was received; fails with {@link UnavailableException} when the
	 *         socket is not open, too much is waiting already, or it ends first
	 */
	public CompletableFuture<Void> send(String text) {
		Outgoing message = new Outgoing(Objects.requireNonNull(text, "text"), new CompletableFuture<>());
		boolean first;
		synchronized (queue) {
			if (!isOpen()) return CompletableFuture.failedFuture(new UnavailableException(NOT_OPEN));
			first = queue.isEmpty();
			if (!first && queued + text.length() > settings.maxQueued()) {
				return CompletableFuture.failedFuture(new UnavailableException(QUEUE_FULL));
			}
			queue.add(message);
			queued += text.length();
		}
		if (first) write(message);
		return message.written();
	}

	private void write(Outgoing message) {
		// Off the socket's thread, which the sender's own continuation must not hold
		socket.sendText(message.text(), true).whenCompleteAsync((ws, failure) -> {
			if (failure != null) {
				end(failed(failure), WebSocket::abort);
				return;
			}
			Outgoing next;
			synchronized (queue) {
				if (queue.peek() != message) return; // it ended meanwhile
				queue.poll();
				queued -= message.text().length();
				next = queue.peek();
			}
			message.written().complete(null);
			if (next != null) write(next);
		}, AAdapter.VIRTUAL_EXECUTOR);
	}

	// ========== Ending ==========

	/**
	 * Closes it normally. Idempotent, and waits neither for the other side nor
	 * for messages still to be written, which fail.
	 */
	@Override
	public void close() { close(WebSocket.NORMAL_CLOSURE, ""); }

	/**
	 * As {@link #close()}, telling the other side why.
	 *
	 * @param code 1000, or one of an application's own from 3000 to 4999
	 * @param reason at most 123 bytes of UTF-8
	 */
	public void close(int code, String reason) {
		if (code != WebSocket.NORMAL_CLOSURE && (code < 3000 || code > 4999)) throw new IllegalArgumentException(BAD_CODE);
		if (reason.getBytes(StandardCharsets.UTF_8).length > MAX_REASON) throw new IllegalArgumentException(BAD_REASON);
		end(new SocketEnd(SocketEnd.Kind.CLOSED_HERE, null, CLOSED_HERE), ws -> finish(ws, code, reason));
	}

	private static void finish(WebSocket ws, int code, String reason) {
		ws.sendClose(code, reason).orTimeout(CLOSE_MILLIS, TimeUnit.MILLISECONDS).whenComplete((done, failure) -> ws.abort());
	}

	private interface Drop { void drop(WebSocket ws); }

	/** Ends it once: stops the pings, fails what is waiting, releases the socket and says so. */
	private void end(SocketEnd end, Drop drop) {
		if (!finished.compareAndSet(false, true)) return;
		Future<?> next = ping;
		if (next != null) next.cancel(false);
		List<Outgoing> unsent;
		synchronized (queue) {
			unsent = new ArrayList<>(queue);
			queue.clear();
			queued = 0;
		}
		AAdapter.VIRTUAL_EXECUTOR.execute(() -> {
			UnavailableException failure = new UnavailableException(end.reason());
			for (Outgoing message : unsent) message.written().completeExceptionally(failure);
			opened.completeExceptionally(failure);
			try {
				listener.closed(end);
			} catch (RuntimeException | Error e) {
				reported(e);
			} finally {
				ended.complete(end);
			}
		});
		WebSocket ws = socket;
		if (ws != null) drop.drop(ws);
	}

	private static SocketEnd failed(Throwable failure) {
		Throwable cause = failure;
		while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
		if (cause instanceof WebSocketHandshakeException refused) {
			int status = refused.getResponse().statusCode();
			return new SocketEnd(SocketEnd.Kind.REFUSED, status, REFUSED.formatted(status));
		}
		if (cause instanceof IllegalArgumentException) return new SocketEnd(SocketEnd.Kind.FAILED, null, NOT_ACCEPTED);
		String detail = cause.getMessage();
		return new SocketEnd(SocketEnd.Kind.FAILED, null, BROKEN.formatted((detail == null) ? cause.getClass().getSimpleName() : detail));
	}

	/** The end a listener's exception brings: its own reason, or a report of a fault in it. */
	private static SocketEnd reported(Throwable failure) {
		Throwable cause = failure;
		while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
		return new SocketEnd(SocketEnd.Kind.FAILED, null, String.valueOf(FaultException.within(HANDLING, LISTENER, cause).getMessage()));
	}

	// ========== Hearing ==========

	private void schedulePing(WebSocket ws) {
		ping = settings.clock().schedule(settings.pingMillis(), () -> {
			if (finished.get()) return;
			// Counted before it is sent, so its answer is never missed
			if (!held && unheard.getAndIncrement() >= SILENT_PINGS) {
				end(new SocketEnd(SocketEnd.Kind.SILENT, null, SILENT), WebSocket::abort);
				return;
			}
			ws.sendPing(ByteBuffer.allocate(0)).exceptionally(failure -> {
				log.debug("WebSocket ping to {} not sent: {}", (target == null) ? "a client" : target, failure.toString());
				return ws;
			});
			schedulePing(ws);
		});
		if (finished.get()) ping.cancel(false);
	}

	/** The JDK client calls these one at a time, each needing a {@link WebSocket#request}. */
	private final class Events implements WebSocket.Listener {
		private final StringBuilder message = new StringBuilder();

		@Override public void onOpen(WebSocket ws) {
			unheard.set(0);
			socket = ws;
			if (finished.get()) { // closed while it was opening
				ws.abort();
				return;
			}
			schedulePing(ws);
			handle(ws, () -> {
				listener.opened(SocketConnection.this);
				return null;
			}, () -> opened.complete(null));
		}

		@Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
			unheard.set(0);
			if (message.length() + data.length() > settings.maxMessage()) {
				// The JDK client cannot send the codes that mean too big (1009) or unsupported (1003)
				end(new SocketEnd(SocketEnd.Kind.OVERSIZED, null, OVERSIZED.formatted(settings.maxMessage())), WebSocket::abort);
				return null;
			}
			message.append(data);
			if (!last) {
				ws.request(1);
				return null;
			}
			String text = message.toString();
			message.setLength(0);
			worked = true;
			handle(ws, () -> listener.message(SocketConnection.this, text), () -> {});
			return null;
		}

		/** Runs a listener call, and once it is done says so and reads on. */
		private void handle(WebSocket ws, Supplier<CompletionStage<?>> call, Runnable handled) {
			held = true;
			CompletableFuture.supplyAsync(call, AAdapter.VIRTUAL_EXECUTOR)
				.thenCompose(done -> (done == null) ? CompletableFuture.completedFuture(null) : done)
				.whenComplete((done, failure) -> {
					if (failure != null) {
						end(reported(failure), WebSocket::abort);
						return;
					}
					unheard.set(0);
					held = false;
					handled.run();
					ws.request(1);
				});
		}

		@Override public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
			end(new SocketEnd(SocketEnd.Kind.FAILED, null, BINARY), WebSocket::abort);
			return null;
		}

		@Override public CompletionStage<?> onPing(WebSocket ws, ByteBuffer data) {
			unheard.set(0);
			ws.request(1);
			return null;
		}

		@Override public CompletionStage<?> onPong(WebSocket ws, ByteBuffer data) {
			unheard.set(0);
			worked = true;
			ws.request(1);
			return null;
		}

		@Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
			end(new SocketEnd(SocketEnd.Kind.CLOSED, code, (reason == null || reason.isBlank()) ? CLOSED.formatted(code) : reason),
				socket -> finish(socket, WebSocket.NORMAL_CLOSURE, ""));
			return null;
		}

		@Override public void onError(WebSocket ws, Throwable error) {
			SocketEnd end = (error instanceof MessageTooLargeException)
				? new SocketEnd(SocketEnd.Kind.OVERSIZED, null, OVERSIZED.formatted(settings.maxMessage())) : failed(error);
			end(end, WebSocket::abort);
		}
	}
}
