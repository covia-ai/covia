package covia.venue.server;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;

import covia.venue.Config;
import covia.venue.api.ApiErrors;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;

/**
 * What a venue does for every WebSocket route, its own or an embedder's: the
 * check on a browser's origin before the upgrade, and the end of the sockets
 * still open when the venue closes. The policy a route opts into with
 * {@link VenueRouteFeature} is the HTTP one, applied by the same handlers
 * ({@link #before}).
 */
final class WebSocketPolicy {

	/** How long closing the venue waits for its sockets to be told. */
	private static final long CLOSE_MILLIS = 2_000;

	/** What an open socket is told when the venue closes. */
	static final String VENUE_CLOSING = "Venue closing";

	private final Config config;
	private final Set<Session> open = ConcurrentHashMap.newKeySet();
	private volatile boolean closing;

	WebSocketPolicy(Config config) {
		this.config = config;
	}

	/** Registers the origin check and the record of open sockets, on every WebSocket route. */
	void register(RoutesConfig routes) {
		before(routes, this::requireOrigin);
		routes.wsBefore(ws -> {
			ws.onConnect(ctx -> {
				open.add(ctx.session);
				// One that opened as the venue began to close
				if (closing) close(ctx.session);
			});
			ws.onClose(ctx -> open.remove(ctx.session));
		});
	}

	/**
	 * Registers {@code handler} to run before every WebSocket upgrade, in the
	 * order registered, as {@code before} and {@code beforeMatched} handlers run
	 * for HTTP. One that refuses ({@link Context#skipRemainingHandlers}) ends
	 * the request with its answer, and no socket opens.
	 */
	static void before(RoutesConfig routes, Handler handler) {
		routes.wsBeforeUpgrade(ctx -> {
			handler.handle(ctx);
			// Javalin sends a refused upgrade its status and headers, not its body
			if (ctx.statusCode() >= 400) writeBody(ctx);
		});
	}

	private static void writeBody(Context ctx) throws IOException {
		try (InputStream body = ctx.resultInputStream()) {
			if (body != null) body.transferTo(ctx.res().getOutputStream());
		}
	}

	/**
	 * Browsers let any page open a WebSocket and leave the check to the server,
	 * so one is refused unless its page's origin is allowed. A client that is
	 * not a browser sends no origin.
	 */
	private void requireOrigin(Context ctx) {
		String origin = ctx.header("Origin");
		if (origin == null || config.allowsSocketOrigin(origin)) return;
		ApiErrors.write(ctx, 403, VenueServer.CORS_ORIGIN_DENIED);
		ctx.skipRemainingHandlers();
	}

	/** Tells every open socket that the venue is closing, and waits briefly until they have been told. */
	void close() {
		closing = true;
		List<CompletableFuture<Void>> told = new ArrayList<>();
		for (Session session : open) told.add(close(session));
		CompletableFuture.allOf(told.toArray(CompletableFuture[]::new))
			.completeOnTimeout(null, CLOSE_MILLIS, TimeUnit.MILLISECONDS)
			.exceptionally(failure -> null) // one already closed
			.join();
	}

	private static CompletableFuture<Void> close(Session session) {
		Callback.Completable told = new Callback.Completable();
		session.close(StatusCode.SHUTDOWN, VENUE_CLOSING, told);
		return told;
	}
}
