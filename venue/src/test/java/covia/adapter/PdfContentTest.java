package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.exception.InvalidInputException;
import covia.exception.UnsupportedException;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * A PDF in a user message reaches each provider that takes one in that
 * provider's own form, and is refused before anything is sent to one that
 * doesn't (MODELS.md §5.6).
 */
public class PdfContentTest {

	private static final String DATA = Base64.getEncoder().encodeToString("%PDF-1.7 test".getBytes(StandardCharsets.UTF_8));
	private static final String URI = "data:application/pdf;base64," + DATA;
	private static final ACell QUESTION = Maps.of("type", "text", "text", "what is the total?");

	private final List<String> requests = new CopyOnWriteArrayList<>();
	private HttpServer server;

	@BeforeEach
	public void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			exchange.sendResponseHeaders(400, -1);
			exchange.close();
		});
		server.start();
	}

	@AfterEach
	public void stop() { server.stop(0); }

	private static ACell document(String mediaType) {
		return Maps.of("type", "document", "source", Maps.of("type", "base64", "mediaType", mediaType, "data", DATA));
	}

	private RuntimeException ask(String provider, ACell... blocks) { return ask(provider, false, blocks); }

	private RuntimeException ask(String provider, boolean responsesApi, ACell... blocks) {
		StreamedChatModel model = ProviderModels.model(provider, "key", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
			"m", Duration.ofSeconds(5), LangChainAdapter.extractTuning(Maps.of("maxTokens", 100),
				Maps.of("options", Maps.of("responsesApi", responsesApi))), null);
		return assertThrows(RuntimeException.class, () -> LangChainAdapter.callModel(provider, "m", model,
			Vectors.of((ACell) Maps.of("role", "user", "content", Vectors.of(blocks))), null, null, Set.of()));
	}

	/** The parts of the user message the provider was sent. */
	private ACell sent(String provider) {
		requests.clear();
		ask(provider, document("application/pdf"), QUESTION);
		assertEquals(1, requests.size(), provider);
		ACell content = RT.getIn(JSON.parse(requests.get(0)), "messages", 0L, "content");
		assertEquals(QUESTION, RT.getIn(content, 1L), provider);
		return RT.getIn(content, 0L);
	}

	@Test
	public void eachProviderGetsItsOwnForm() {
		assertEquals(Maps.of("type", "document", "source",
			Maps.of("type", "base64", "media_type", "application/pdf", "data", DATA)), sent("anthropic"));
		for (String provider : List.of("openai", "openrouter")) {
			ACell part = sent(provider);
			assertEquals("file", RT.getIn(part, "type").toString());
			assertEquals(URI, RT.getIn(part, "file", "file_data").toString());
		}
		assertEquals(Maps.of("type", "image_url", "image_url", Maps.of("url", URI)), sent("gemini"));
		assertEquals(Maps.of("type", "document_url", "document_url", URI), sent("mistral"));
	}

	@Test
	public void theResponsesApiHasOneFormForAll() {
		for (String provider : List.of("openai", "openrouter", "mistral")) {
			requests.clear();
			ask(provider, true, document("application/pdf"), QUESTION);
			assertEquals(1, requests.size(), provider);
			ACell content = RT.getIn(JSON.parse(requests.get(0)), "input", 0L, "content");
			assertEquals("input_file", RT.getIn(content, 0L, "type").toString(), provider);
			assertEquals(URI, RT.getIn(content, 0L, "file_data").toString(), provider);
			assertEquals("input_text", RT.getIn(content, 1L, "type").toString(), provider);
		}
	}

	/** Jackson reads no string of over 20 million characters unless told to, and a file is one string. */
	@Test
	public void aLargePdfGoesOutInTheSameForm() {
		String data = "A".repeat(21_000_000);
		ACell large = Maps.of("type", "document", "source", Maps.of("type", "base64", "mediaType", "application/pdf", "data", data));
		ask("mistral", large);
		ask("openai", true, large);
		assertEquals(2, requests.size());
		for (String type : List.of("document_url", "input_file")) {
			String request = requests.remove(0);
			assertTrue(request.contains("\"type\":\"" + type + "\""), type);
			assertTrue(request.contains(data), type);
			assertFalse(request.contains("stream_options"), type);
		}
	}

	@Test
	public void anImageKeepsItsDetailBesideAPdf() {
		ask("openai", Maps.of("type", "image", "source",
			Maps.of("type", "base64", "mediaType", "image/png", "data", DATA, "detail", "high")), document("application/pdf"));
		ACell content = RT.getIn(JSON.parse(requests.get(0)), "messages", 0L, "content");
		assertEquals("high", RT.getIn(content, 0L, "image_url", "detail").toString());
		assertEquals(URI, RT.getIn(content, 1L, "file", "file_data").toString());
	}

	@Test
	public void aProviderThatTakesNoneIsNotAsked() {
		for (String provider : List.of("xai", "deepseek", "ollama")) {
			for (boolean responsesApi : new boolean[] {false, true}) {
				RuntimeException e = ask(provider, responsesApi, document("application/pdf"), QUESTION);
				assertEquals(UnsupportedException.class, e.getClass(), provider);
				assertTrue(e.getMessage().contains(LangChainAdapter.NO_PDF.formatted(provider)), e.getMessage());
			}
		}
		assertTrue(requests.isEmpty());
	}

	@Test
	public void onlyAPdfIsADocument() {
		RuntimeException e = ask("anthropic", document("text/csv"));
		assertEquals(InvalidInputException.class, e.getClass());
		assertTrue(e.getMessage().contains(LangChainAdapter.NOT_A_PDF.formatted("text/csv")), e.getMessage());
		assertTrue(requests.isEmpty());
	}

	@Test
	public void aStoredPdfIsReadByReference() {
		var ctx = RequestContext.of(TestEngine.uniqueDID("pdf-ref"));
		var jobs = TestEngine.ENGINE.jobs();
		jobs.invokeOperation("v/ops/dlfs/create-drive", Maps.of("name", "vault"), ctx).awaitResult(5000);
		for (String file : List.of("report.pdf", "scan.png")) {
			jobs.invokeOperation("v/ops/dlfs/write", Maps.of("drive", "vault", "path", file, "bytes", DATA), ctx).awaitResult(5000);
		}
		var adapter = (LangChainAdapter) TestEngine.ENGINE.getAdapter("langchain");

		assertEquals(document("application/pdf"),
			RT.getIn(adapter.resolveContentRefs(referring("dlfs/vault/report.pdf"), ctx), 0L, "content", 0L));
		assertThrows(InvalidInputException.class, () -> adapter.resolveContentRefs(referring("dlfs/vault/scan.png"), ctx));
	}

	private static AVector<ACell> referring(String ref) {
		return Vectors.of((ACell) Maps.of("role", "user", "content", Vectors.of(
			Maps.of("type", "document", "source", Maps.of("type", "asset", "ref", ref)))));
	}
}
