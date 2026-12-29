package covia.venue.server;

import static org.junit.jupiter.api.Assertions.*;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Isolated;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import covia.adapter.AAdapter;
import covia.exception.FaultException;
import covia.exception.InvalidInputException;
import covia.grid.AContent;
import covia.venue.Config;
import covia.venue.RequestContext;
import covia.venue.TestLogs;
import covia.venue.storage.ContentProvider;
import io.javalin.config.RoutesConfig;
import io.javalin.http.BadRequestResponse;

/** A response that fails once it has started never passes for whole; one that has not is replaced by the error (#963). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Isolated // silences the logs of the failures it provokes
class StreamedBodyTest {

	/** More than the server holds back before it sends. */
	private static final int LARGE = 300_000;
	/** Little enough to be held back. */
	private static final int SMALL = 100;

	private final HttpClient http = HttpClient.newHttpClient();
	private VenueServer server;

	@BeforeAll void launch() {
		server = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.AUTH, Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, true))), List.of(StreamedBodyTest::routes));
		server.getEngine().registerAdapter(new FailingStore());
	}

	@AfterAll void close() { if (server != null) server.close(); }

	/** Gives {@code good} bytes, then fails, or ends when {@code failure} is null. */
	private static InputStream source(int good, Exception failure) {
		return new InputStream() {
			private int left = good;

			@Override public int read() throws IOException {
				byte[] one = new byte[1];
				return (read(one, 0, 1) < 0) ? -1 : one[0];
			}

			@Override public int read(byte[] bytes, int offset, int length) throws IOException {
				if (left == 0) {
					if (failure instanceof IOException io) throw io;
					if (failure instanceof RuntimeException unchecked) throw unchecked;
					return -1;
				}
				int count = Math.min(length, left);
				Arrays.fill(bytes, offset, offset + count, (byte) 'x');
				left -= count;
				return count;
			}
		};
	}

	private static IOException gone() { return new IOException("injected"); }

	private static void routes(RoutesConfig routes) {
		routes.get("/whole", ctx -> StreamedBody.send(ctx, source(LARGE, null)));
		routes.get("/sent", ctx -> StreamedBody.send(ctx, source(LARGE, gone())));
		routes.get("/sent-unchecked", ctx -> StreamedBody.send(ctx, source(LARGE, new IllegalStateException("injected"))));
		routes.get("/sent-small", ctx -> StreamedBody.send(ctx, source(SMALL, gone())));
		routes.get("/written", ctx -> source(LARGE, gone()).transferTo(ctx.res().getOutputStream()));
		routes.get("/written-refused", ctx -> source(LARGE, new BadRequestResponse("injected")).transferTo(ctx.outputStream()));
		routes.get("/written-expected", ctx -> source(LARGE, new InvalidInputException("injected")).transferTo(ctx.outputStream()));
		routes.get("/written-async", ctx -> ctx.future(() -> CompletableFuture.runAsync(() -> {
			try {
				source(LARGE, gone()).transferTo(ctx.res().getOutputStream());
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		})));
		routes.get("/aborted", ctx -> {
			source(LARGE, null).transferTo(ctx.res().getOutputStream());
			StreamedBody.abort(ctx);
		});
		routes.get("/written-small", ctx -> {
			ctx.header("Content-Length", "500000");
			source(SMALL, gone()).transferTo(ctx.res().getOutputStream());
		});
	}

	/** Content whose stream fails, part-way at {@code failing/<anything>} or before its first byte at {@code failing-at-once/<anything>}. */
	private static final class FailingStore extends AAdapter implements ContentProvider {
		@Override public String getName() { return "failing"; }
		@Override public String getDescription() { return "Content that fails part-way, for tests"; }
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			return CompletableFuture.completedFuture(input);
		}
		@Override public Resolved getContent(AString ref, RequestContext ctx) {
			String path = ref.toString();
			if (!path.startsWith("failing/") && !path.startsWith("failing-at-once/")) return null;
			int good = path.startsWith("failing/") ? LARGE : 0;
			return new Resolved(new AContent() {
				@Override public ABlob getBlob() { return null; }
				@Override public InputStream getInputStream() { return source(good, gone()); }
				@Override public long getSize() { return LARGE * 2L; }
			}, "application/pdf");
		}
	}

	private HttpResponse<String> get(String path, String encoding) throws Exception {
		return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path))
			.header("Accept-Encoding", encoding).build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.ISO_8859_1));
	}

	private void assertCutOff(String path) throws Exception {
		TestLogs.quiet(FaultException.class, () -> TestLogs.quiet(StreamedBody.class, () -> {
			for (String encoding : List.of("identity", "gzip")) {
				assertThrows(IOException.class, () -> get(path, encoding), path + " " + encoding);
			}
		}));
	}

	@Test void aBodyThatDoesNotFailArrivesWhole() throws Exception {
		HttpResponse<String> response = get("/whole", "identity");
		assertEquals(200, response.statusCode());
		assertEquals(LARGE, response.body().length());
	}

	@Test void aStartedResponseThatFailsIsCutOff() throws Exception {
		for (String path : List.of("/sent", "/sent-unchecked", "/written", "/written-refused", "/written-expected",
				"/written-async", "/aborted")) {
			assertCutOff(path);
		}
	}

	@Test void theVenuesOwnContentRouteCutsOffAFailedDownload() throws Exception {
		assertCutOff("/api/v1/content/failing/report.pdf");
	}

	@Test void aResponseThatFailsBeforeAnythingIsSentAnswersTheErrorAlone() throws Exception {
		for (String path : List.of("/written-small", "/sent-small", "/api/v1/content/failing-at-once/report.pdf")) {
			TestLogs.quiet(FaultException.class, () -> {
				HttpResponse<String> response = get(path, "identity");
				assertEquals(500, response.statusCode(), path);
				assertFalse(response.body().contains("xxx"), path);
				assertFalse(response.body().isEmpty(), path);
			});
		}
	}

	@Test void aSourceThatFailsAtOnceIsClosed() {
		AtomicBoolean closed = new AtomicBoolean();
		IOException failure = gone();
		assertSame(failure, assertThrows(IOException.class, () -> StreamedBody.send(null, new FilterInputStream(source(0, failure)) {
			@Override public void close() { closed.set(true); }
		})));
		assertTrue(closed.get());
	}
}
