package covia.grid.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import com.sun.net.httpserver.HttpServer;

/**
 * Requests are answered, time out and are cancelled while Java's shared
 * thread pool is busy. Isolated, because the pool is the whole JVM's.
 */
@Isolated
public class HttpClientsTest {
	private static final int WAIT_S = 10;

	private final CountDownLatch release = new CountDownLatch(1);
	/** How many requests more to refuse with a 429. */
	private final AtomicInteger refusals = new AtomicInteger();
	private HttpServer server;
	private String base;

	@BeforeEach void start() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		server.createContext("/", exchange -> {
			boolean refuse = refusals.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
			byte[] body = "{\"status\":\"OK\"}".getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(refuse ? 429 : 200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
		base = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	/** Occupies every thread of the shared pool until the test ends. */
	private void occupyPool() {
		for (int i = 0; i < 2 * ForkJoinPool.getCommonPoolParallelism(); i++) {
			ForkJoinPool.commonPool().execute(() -> {
				try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
			});
		}
	}

	@AfterEach void stop() {
		release.countDown();
		server.stop(0);
	}

	private static HttpRequest get(String url) { return HttpRequest.newBuilder(URI.create(url)).build(); }

	private static Throwable failure(CompletableFuture<?> future) {
		return assertThrows(ExecutionException.class, () -> future.get(WAIT_S, TimeUnit.SECONDS)).getCause();
	}

	@Test void answersWhileTheSharedPoolIsBusy() throws Exception {
		occupyPool();
		try (HttpClient client = HttpClients.newBuilder().connectTimeout(Duration.ofSeconds(WAIT_S)).build()) {
			var answer = client.sendAsync(get(base + "/"), BodyHandlers.ofString());
			assertEquals(200, answer.get(WAIT_S, TimeUnit.SECONDS).statusCode());
			// Nor does what depends on the answer need the pool
			assertEquals(200, answer.thenApplyAsync(r -> r.statusCode()).get(WAIT_S, TimeUnit.SECONDS));
		}
	}

	/** A request's own timeout is seen, and cancelling the answer, or what is made of it, ends the request. */
	@Test void requestsEndWhileTheSharedPoolIsBusy() throws Exception {
		occupyPool();
		HttpClient client = HttpClients.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
		try (ServerSocket silent = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
			String url = "http://127.0.0.1:" + silent.getLocalPort() + "/";
			assertInstanceOf(HttpTimeoutException.class, failure(client.sendAsync(
				HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(200)).build(), BodyHandlers.ofString())));
			silent.accept().close();
			for (boolean dependent : new boolean[] {false, true}) {
				var answer = client.sendAsync(get(url), BodyHandlers.ofString());
				CompletableFuture<?> cancelled = dependent ? answer.thenApply(r -> r.body()) : answer;
				try (Socket socket = silent.accept()) {
					socket.setSoTimeout(WAIT_S * 1000);
					assertTrue(cancelled.cancel(true));
					while (socket.getInputStream().read() >= 0) { /* the request, then the end of the connection */ }
				}
				assertTrue(answer.handle((r, e) -> e != null).get(WAIT_S, TimeUnit.SECONDS));
			}
		}
	}

	/** Failures are those of the JDK's client. */
	@Test void failuresAreTheJdkClients() throws Exception {
		HttpClient client = HttpClients.newBuilder().build();
		int port;
		try (ServerSocket closed = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) { port = closed.getLocalPort(); }
		assertInstanceOf(ConnectException.class, failure(client.sendAsync(get("http://127.0.0.1:" + port + "/"), BodyHandlers.ofString())));
		RuntimeException refused = new IllegalStateException("refused by the body handler");
		assertEquals(refused, failure(client.sendAsync(get(base + "/"), info -> { throw refused; })));
	}

	/** More requests may wait for a permit than the shared pool has threads, and a 429 is retried. */
	@Test void venueRequestsDoNotNeedTheSharedPool() throws Exception {
		VenueHTTP venue = VenueHTTP.create(URI.create(base));
		venue.setMaxConcurrentRequests(1);
		List<CompletableFuture<?>> asked = new ArrayList<>();
		for (int i = 0; i < 4 * (ForkJoinPool.getCommonPoolParallelism() + 1); i++) asked.add(venue.getStatus());
		CompletableFuture.allOf(asked.toArray(CompletableFuture[]::new)).get(WAIT_S, TimeUnit.SECONDS);

		occupyPool();
		venue.setRetryPolicy(new RetryPolicy(2, 1, 10, 1000));
		refusals.set(1);
		venue.getStatus().get(WAIT_S, TimeUnit.SECONDS);
		assertEquals(0, refusals.get());
	}
}
