package covia.venue.socket;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.ServerConnector;

import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.websocket.WsCloseStatus;
import io.javalin.websocket.WsConnectContext;

import covia.venue.TestSignal;

/** The other side of a socket under test, and a listener that records what it hears. */
public final class TestPeers {

	private TestPeers() {}

	public static <T> T take(BlockingQueue<T> queue) throws InterruptedException {
		T next = queue.poll(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS);
		assertNotNull(next, "nothing arrived");
		return next;
	}

	/**
	 * A server on a free loopback port whose handlers run on virtual threads, as
	 * a venue's do. It has one selector: Jetty's default is half the cores, each a
	 * virtual thread that holds its carrier, so a few servers at once would leave
	 * no carrier for anything else in the process.
	 */
	public static Javalin serve(Consumer<JavalinConfig> configure) {
		return Javalin.create(config -> {
			config.startup.showJavalinBanner = false;
			config.concurrency.useVirtualThreads = true;
			config.jetty.addConnector((server, http) -> {
				ServerConnector connector = new ServerConnector(server, 1, 1, new HttpConnectionFactory(http));
				connector.setHost("127.0.0.1");
				connector.setPort(0);
				return connector;
			});
			configure.accept(config);
		}).start();
	}

	/**
	 * A real server: {@code /link} accepts, {@code /held} accepts once {@link #release} completes,
	 * {@code /refused} answers 403 and {@code /moved} redirects to {@code /link}.
	 */
	public static final class Server implements AutoCloseable {
		public record Close(int code, String reason) {}

		public final BlockingQueue<WsConnectContext> connections = new LinkedBlockingQueue<>();
		public final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
		public final BlockingQueue<Close> closes = new LinkedBlockingQueue<>();
		/** An entry for each opening that {@code /held} has begun to hold. */
		public final BlockingQueue<String> holding = new LinkedBlockingQueue<>();
		public final CompletableFuture<Void> release = new CompletableFuture<>();
		private final Javalin app = serve(config -> {
			config.routes.wsBeforeUpgrade("/refused", ctx -> {
				ctx.status(403);
				ctx.skipRemainingHandlers();
			});
			config.routes.ws("/refused", ws -> {});
			config.routes.wsBeforeUpgrade("/moved", ctx -> {
				ctx.redirect("/link");
				ctx.skipRemainingHandlers();
			});
			config.routes.ws("/moved", ws -> {});
			config.routes.wsBeforeUpgrade("/held", ctx -> {
				holding.add(ctx.path());
				release.get(10, TimeUnit.SECONDS);
			});
			for (String path : List.of("/link", "/held")) {
				config.routes.ws(path, ws -> {
					ws.onConnect(connections::add);
					ws.onMessage(ctx -> messages.add(ctx.message()));
					ws.onClose(ctx -> closes.add(new Close(ctx.status(), ctx.reason())));
				});
			}
		});

		public SocketTarget target(String path) {
			return new SocketTarget(URI.create("ws://127.0.0.1:" + app.port() + path), Map.of("X-Token", "t1"));
		}

		static void close(WsConnectContext ctx, int code, String reason) { ctx.closeSession(code, reason); }

		/** Closes a connection taken from {@link #connections}: a client can be open before its server has noted it. */
		public static void closeNormally(WsConnectContext ctx) { ctx.closeSession(WsCloseStatus.NORMAL_CLOSURE); }

		@Override public void close() { app.stop(); }
	}

	/** Completes the handshake, then neither reads nor sends anything. */
	static final class DeafServer implements AutoCloseable {
		private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		private final List<Socket> accepted = new CopyOnWriteArrayList<>();

		DeafServer() throws IOException {
			Thread.ofVirtual().start(() -> {
				try {
					while (true) accept(server.accept());
				} catch (Exception closed) {
					// the test is over
				}
			});
		}

		private void accept(Socket socket) throws Exception {
			accepted.add(socket);
			var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
			String key = null;
			for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
				if (line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, 18)) key = line.substring(18).strip();
			}
			String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
				.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
			socket.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
				+ "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
		}

		SocketTarget target() {
			return new SocketTarget(URI.create("ws://127.0.0.1:" + server.getLocalPort() + "/"), Map.of());
		}

		@Override public void close() throws IOException {
			server.close();
			for (Socket socket : accepted) socket.close();
		}
	}

	static final class Recorder implements SocketListener {
		final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
		final BlockingQueue<SocketEnd> ends = new LinkedBlockingQueue<>();
		final BlockingQueue<SocketConnection> opens = new LinkedBlockingQueue<>();
		volatile Function<String, CompletionStage<?>> handler = text -> CompletableFuture.completedFuture(null);

		@Override public void opened(SocketConnection connection) { opens.add(connection); }

		@Override public CompletionStage<?> message(SocketConnection connection, String text) {
			messages.add(text);
			return handler.apply(text);
		}

		@Override public void closed(SocketEnd end) { ends.add(end); }
	}
}
