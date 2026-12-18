package covia.venue.socket;

import java.io.IOException;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;

import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;

/**
 * A socket another side opened on one of the venue's routes, in the shape of the
 * JDK's own, so {@link SocketConnection} keeps both kinds with one
 * implementation.
 *
 * <p>The server reads the next frame as soon as a handler returns, where the
 * JDK's client waits to be asked. Each handler here therefore returns only once
 * the next frame has been asked for, or the socket has gone. Handlers run on
 * virtual threads, so waiting holds no scarce one.</p>
 */
final class ServedSocket implements WebSocket {

	private static final String ATTRIBUTE = "covia.servedSocket";
	/** The most bytes a character takes in UTF-8, which the server's own limit counts in. */
	private static final long MAX_CHAR_BYTES = 3;
	private static final String PROTOCOL = "Sec-WebSocket-Protocol";
	private static final String LOST = "the connection was lost";

	private final Session session;
	private final String protocol;
	private final Listener listener;
	private volatile CompletableFuture<Void> asked = new CompletableFuture<>();
	private volatile boolean over;

	private ServedSocket(Session session, Listener listener) {
		this.session = session;
		this.listener = listener;
		String chosen = session.getUpgradeResponse().getHeader(PROTOCOL);
		this.protocol = (chosen == null) ? "" : chosen;
	}

	static void serve(WsConfig ws, SocketSettings settings, Function<WsContext, Listener> listeners) {
		ws.onConnect(ctx -> {
			ctx.session.setMaxTextMessageSize(settings.maxMessage() * MAX_CHAR_BYTES);
			ctx.session.setIdleTimeout(Duration.ZERO); // silence is judged by pings
			ServedSocket socket = new ServedSocket(ctx.session, listeners.apply(ctx));
			ctx.attribute(ATTRIBUTE, socket);
			socket.hear(listener -> listener.onOpen(socket));
		});
		ws.onMessage(ctx -> heard(ctx, (socket, listener) -> listener.onText(socket, ctx.message(), true)));
		ws.onBinaryMessage(ctx -> heard(ctx, (socket, listener) -> listener.onBinary(socket, ByteBuffer.allocate(0), true)));
		ws.onPing(ctx -> heard(ctx, (socket, listener) -> listener.onPing(socket, ByteBuffer.allocate(0))));
		ws.onPong(ctx -> heard(ctx, (socket, listener) -> listener.onPong(socket, ByteBuffer.allocate(0))));
		ws.onError(ctx -> ended(ctx, (socket, listener) -> listener.onError(socket, ctx.error())));
		ws.onClose(ctx -> ended(ctx, (socket, listener) -> {
			if (ctx.status() == StatusCode.ABNORMAL) {
				listener.onError(socket, new IOException(LOST));
			} else {
				listener.onClose(socket, ctx.status(), ctx.reason());
			}
		}));
	}

	private interface Event { void on(ServedSocket socket, Listener listener); }

	private static void heard(WsContext ctx, Event event) {
		ServedSocket socket = ctx.attribute(ATTRIBUTE);
		if (socket != null) socket.hear(listener -> event.on(socket, listener));
	}

	private static void ended(WsContext ctx, Event event) {
		ServedSocket socket = ctx.attribute(ATTRIBUTE);
		if (socket == null) return;
		socket.release();
		event.on(socket, socket.listener);
	}

	/** Tells the listener, and returns when it asks for what comes next. */
	private void hear(Consumer<Listener> event) {
		CompletableFuture<Void> next = new CompletableFuture<>();
		asked = next;
		if (over) return;
		event.accept(listener);
		next.join();
	}

	private void release() {
		over = true;
		asked.complete(null);
	}

	@Override public void request(long n) { asked.complete(null); }

	@Override public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) {
		return done(callback -> session.sendText(data.toString(), callback));
	}

	@Override public CompletableFuture<WebSocket> sendBinary(ByteBuffer data, boolean last) {
		return done(callback -> session.sendBinary(data, callback));
	}

	@Override public CompletableFuture<WebSocket> sendPing(ByteBuffer message) {
		return done(callback -> session.sendPing(message, callback));
	}

	@Override public CompletableFuture<WebSocket> sendPong(ByteBuffer message) {
		return done(callback -> session.sendPong(message, callback));
	}

	@Override public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) {
		release();
		return done(callback -> session.close(statusCode, reason, callback));
	}

	private CompletableFuture<WebSocket> done(Consumer<Callback> send) {
		Callback.Completable callback = new Callback.Completable();
		try {
			send.accept(callback);
		} catch (RuntimeException e) { // a session that has closed may refuse outright
			callback.fail(e);
		}
		return callback.thenApply(done -> this);
	}

	@Override public String getSubprotocol() { return protocol; }

	@Override public boolean isOutputClosed() { return !session.isOpen(); }

	@Override public boolean isInputClosed() { return over || !session.isOpen(); }

	@Override public void abort() {
		release();
		session.disconnect();
	}
}
