package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.auth.ucan.Capability;
import convex.core.data.Vectors;
import covia.adapter.agent.CannotContinueException;
import covia.api.Abilities;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.venue.SecretStore;
import covia.exception.UnavailableException;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * A provider's own list of models ({@code langchain:models} with
 * {@code live: true}, MODELS.md §6.1), against answers in the providers'
 * documented shapes. Nothing here leaves the machine.
 */
class LiveModelsTest {

	private static final String KEY = "sk-fixture-key";

	/** One request as a provider would see it. */
	private record Asked(URI url, Map<String, String> headers) {}

	/** Answers each request with the next of {@code bodies}, and keeps what was asked. */
	private static LiveModels.Transport answering(List<Asked> asked, String... bodies) {
		return (url, headers) -> {
			asked.add(new Asked(url, headers));
			return new LiveModels.Reply(200, bodies[asked.size() - 1]);
		};
	}

	private static List<String> ids(AVector<ACell> models) {
		List<String> ids = new ArrayList<>();
		for (long i = 0; i < models.count(); i++) ids.add(RT.getIn(models.get(i), "id").toString());
		return ids;
	}

	private static List<String> labels(AVector<ACell> models) {
		List<String> labels = new ArrayList<>();
		for (long i = 0; i < models.count(); i++) labels.add(RT.getIn(models.get(i), "label").toString());
		return labels;
	}

	// ========== What each provider is asked, and how its answer is read ==========

	private static final Map<String, String> OPENAI_FORMAT_ENDPOINTS = Map.of(
		"openai", "https://api.openai.com/v1/models",
		"xai", "https://api.x.ai/v1/models",
		"mistral", "https://api.mistral.ai/v1/models",
		"deepseek", "https://api.deepseek.com/v1/models",
		"openrouter", "https://openrouter.ai/api/v1/models",
		"gemini", "https://generativelanguage.googleapis.com/v1beta/openai/models");

	@Test
	void anOpenAiFormatProviderIsAskedOnceAtItsOwnEndpointWithABearerKey() {
		OPENAI_FORMAT_ENDPOINTS.forEach((provider, url) -> {
			List<Asked> asked = new ArrayList<>();
			AVector<ACell> models = LiveModels.list(LangChainAdapter.provider(provider), KEY, answering(asked,
				"{\"object\":\"list\",\"data\":[{\"id\":\"model-a\",\"object\":\"model\",\"owned_by\":\"x\"},{\"id\":\"model-b\"}]}"));

			assertEquals(List.of(new Asked(URI.create(url), Map.of("Authorization", "Bearer " + KEY))), asked, provider);
			assertEquals(List.of("model-a", "model-b"), ids(models), provider);
			assertEquals(List.of("model-a", "model-b"), labels(models), "a model without a name is labelled by its id");
		});
	}

	@Test
	void aLabelIsTheProvidersNameForTheModel() {
		// Mistral and OpenRouter give `name`; Anthropic and Google `display_name`, which wins
		AVector<ACell> models = LiveModels.list(LangChainAdapter.provider("openrouter"), KEY, answering(new ArrayList<>(),
			"{\"data\":[{\"id\":\"vendor/a\",\"name\":\"Vendor: A\"},"
				+ "{\"id\":\"vendor/b\",\"name\":\"b-name\",\"display_name\":\"Vendor B\"}]}"));

		assertEquals(List.of("vendor/a", "vendor/b"), ids(models));
		assertEquals(List.of("Vendor: A", "Vendor B"), labels(models));
	}

	@Test
	void googlesOwnFieldNamesAModelToo() {
		AVector<ACell> models = LiveModels.list(LangChainAdapter.provider("gemini"), KEY, answering(new ArrayList<>(),
			"{\"data\":[{\"id\":\"models/gemini-next\",\"displayName\":\"Gemini Next\"}]}"));

		assertEquals(List.of("Gemini Next"), labels(models));
	}

	@Test
	void aModelListedAsTakingNoChatIsLeftOut() {
		// Each of these is left out for one reason alone; the last two show what stays
		AVector<ACell> models = LiveModels.list(LangChainAdapter.provider("mistral"), KEY, answering(new ArrayList<>(),
			"{\"data\":[{\"id\":\"plain-ocr\",\"capabilities\":{\"completion_chat\":false}},"
				+ "{\"id\":\"text-embedding-3-small\"},{\"id\":\"models/gemini-embedding-001\"},{\"id\":\"whisper-1\"},"
				+ "{\"id\":\"gpt-4o-transcribe\"},{\"id\":\"tts-1\"},{\"id\":\"dall-e-3\"},{\"id\":\"omni-moderation-latest\"},"
				+ "{\"id\":\"mistral-large\",\"capabilities\":{\"completion_chat\":true}},{\"id\":\"grok-4\"}]}"));

		assertEquals(List.of("mistral-large", "grok-4"), ids(models));
	}

	@Test
	void geminiIdsLoseTheListsPrefix() {
		AVector<ACell> models = LiveModels.list(LangChainAdapter.provider("gemini"), KEY, answering(new ArrayList<>(),
			"{\"object\":\"list\",\"data\":[{\"id\":\"models/gemini-next\",\"display_name\":\"Gemini Next\"},{\"id\":\"plain\"}]}"));

		assertEquals(List.of("gemini-next", "plain"), ids(models));
		assertEquals(List.of("Gemini Next", "plain"), labels(models));
	}

	@Test
	void anthropicIsAskedWithItsOwnHeadersAndEveryPageIsRead() {
		List<Asked> asked = new ArrayList<>();
		AVector<ACell> models = LiveModels.list(LangChainAdapter.provider("anthropic"), KEY, answering(asked,
			"{\"data\":[{\"type\":\"model\",\"id\":\"claude-a\",\"display_name\":\"Claude A\"}],\"has_more\":true,\"last_id\":\"claude a\"}",
			"{\"data\":[{\"type\":\"model\",\"id\":\"claude-b\",\"display_name\":\"Claude B\"}],\"has_more\":false,\"last_id\":\"claude-b\"}"));

		Map<String, String> headers = Map.of("x-api-key", KEY, "anthropic-version", "2023-06-01");
		assertEquals(List.of(
			new Asked(URI.create("https://api.anthropic.com/v1/models?limit=1000"), headers),
			new Asked(URI.create("https://api.anthropic.com/v1/models?limit=1000&after_id=claude+a"), headers)), asked);
		assertEquals(List.of("claude-a", "claude-b"), ids(models));
		assertEquals(List.of("Claude A", "Claude B"), labels(models));
	}

	// ========== A list is whole, or it is a failure ==========

	@Test
	void anyAnswerButOkFailsAndNeverQuotesTheProvider() {
		ChatProvider openai = LangChainAdapter.provider("openai");
		for (int status : new int[] {301, 401, 429, 500}) {
			UnavailableException e = assertThrows(UnavailableException.class, () -> LiveModels.list(openai, KEY,
				(url, headers) -> new LiveModels.Reply(status, "{\"error\":{\"message\":\"Incorrect API key provided: " + KEY + "\"}}")));

			assertEquals(LiveModels.REFUSED.formatted("openai", status), e.getMessage());
			assertNull(e.getCause());
		}
	}

	@Test
	void anAnswerThatCantBeReadFails() {
		ChatProvider anthropic = LangChainAdapter.provider("anthropic");
		List<String> unreadable = List.of(
			"not json",
			"{\"models\":[]}",
			"{\"data\":[{\"name\":\"no id\"}]}",
			"{\"data\":[{\"id\":\"a\"}],\"has_more\":true}");
		for (String body : unreadable) {
			UnavailableException e = assertThrows(UnavailableException.class,
				() -> LiveModels.list(anthropic, KEY, (url, headers) -> new LiveModels.Reply(200, body)), body);

			assertEquals(LiveModels.UNREADABLE.formatted("anthropic"), e.getMessage());
		}
	}

	@Test
	void aFailedLaterPageLeavesNoPartList() {
		List<Asked> asked = new ArrayList<>();
		assertThrows(UnavailableException.class, () -> LiveModels.list(LangChainAdapter.provider("anthropic"), KEY, (url, headers) -> {
			asked.add(new Asked(url, headers));
			return (asked.size() == 1)
				? new LiveModels.Reply(200, "{\"data\":[{\"id\":\"claude-a\"}],\"has_more\":true,\"last_id\":\"claude-a\"}")
				: new LiveModels.Reply(503, "");
		}));
		assertEquals(2, asked.size());
	}

	@Test
	void aListThatNeverEndsFails() {
		List<Asked> asked = new ArrayList<>();
		UnavailableException e = assertThrows(UnavailableException.class,
			() -> LiveModels.list(LangChainAdapter.provider("anthropic"), KEY, (url, headers) -> {
				asked.add(new Asked(url, headers));
				return new LiveModels.Reply(200, "{\"data\":[{\"id\":\"claude-a\"}],\"has_more\":true,\"last_id\":\"claude-a\"}");
			}));

		assertEquals(LiveModels.TOO_LONG.formatted("anthropic", LiveModels.MAX_PAGES), e.getMessage());
		assertEquals(LiveModels.MAX_PAGES, asked.size());
	}

	// ========== The operation ==========

	private static final AMap<AString, ACell> MODELS_OP = Maps.of(Strings.create("operation"),
		Maps.of(Strings.create("adapter"), Strings.create("langchain:models")));

	private static LangChainAdapter adapter() {
		return (LangChainAdapter) TestEngine.ENGINE.getAdapter("langchain");
	}

	private static Throwable failureOf(RequestContext ctx, ACell input) {
		var future = adapter().invokeFuture(ctx, MODELS_OP, input);
		return assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS)).getCause();
	}

	@Test
	void liveNeedsOneProvider() {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("live-needs-provider"));

		Throwable none = failureOf(ctx, Maps.of("live", true));
		assertInstanceOf(InvalidInputException.class, none);
		assertEquals(LangChainAdapter.LIVE_NEEDS_PROVIDER, none.getMessage());

		Throwable unknown = failureOf(ctx, Maps.of("live", true, "provider", "no-such-provider"));
		assertInstanceOf(InvalidInputException.class, unknown);
		assertEquals(LangChainAdapter.LIVE_UNKNOWN_PROVIDER.formatted("no-such-provider"), unknown.getMessage());
	}

	/** Before anything is sent: a caller with no key of its own gets a failure, not the catalogue. */
	@Test
	void aCallerWithoutTheKeyFails() {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("live-no-key"));
		for (String provider : List.of("openai", "anthropic", "gemini", "openrouter", "xai", "mistral", "deepseek")) {
			Throwable failure = failureOf(ctx, Maps.of("live", true, "provider", provider));

			assertInstanceOf(CannotContinueException.class, failure, provider);
			assertTrue(failure.getMessage().startsWith(LangChainAdapter.LIVE_NO_KEY.formatted(provider, "s/")), failure.getMessage());
		}
	}

	/**
	 * A caller that holds the key but acts under caps that lack a grant is
	 * refused where the grant is asked for, which is before anything is sent:
	 * were either check to pass, this would reach for OpenAI.
	 */
	@Test
	void aCallerWithoutAGrantIsRefusedBeforeAnythingIsSent() {
		Engine engine = TestEngine.ENGINE;
		AString did = TestEngine.uniqueDID("live-denied");
		engine.getVenueState().users().ensure(did).secrets().store("OPENAI_API_KEY", KEY, SecretStore.keys(engine.getKeyPair()));
		ACell input = Maps.of("live", true, "provider", "openai");
		ACell invoke = Capability.create(Strings.create(""), Abilities.INVOKE);
		ACell read = Capability.create(Strings.create(""), Capability.CRUD_READ);
		ACell useKey = Capability.create(Strings.create("s/OPENAI_API_KEY"), Abilities.SECRET_USE,
			Maps.of("url", LangChainAdapter.provider("openai").baseUrl));

		Throwable noUse = failureOf(RequestContext.of(did).withCaps(Vectors.of(invoke, read)), input);
		assertInstanceOf(AuthException.class, noUse);
		assertTrue(noUse.getMessage().contains(Abilities.SECRET_USE.toString()), noUse.getMessage());

		Throwable noEgress = failureOf(RequestContext.of(did).withCaps(Vectors.of(invoke, read, useKey)), input);
		assertInstanceOf(AuthException.class, noEgress);
		assertTrue(noEgress.getMessage().contains(Abilities.OUTBOUND_HTTP_GET.toString()), noEgress.getMessage());
		assertFalse(noEgress.getMessage().contains(KEY));
	}

	@Test
	void withoutLiveNothingIsAskedOrAdded() throws Exception {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("live-off"));

		List<AMap<AString, ACell>> inputs = List.of(Maps.of("provider", "openai"), Maps.of("provider", "openai", "live", false));
		for (ACell input : inputs) {
			ACell result = adapter().invokeFuture(ctx, MODELS_OP, input).get(10, TimeUnit.SECONDS);
			AVector<ACell> providers = RT.ensureVector(RT.getIn(result, "providers"));
			assertEquals(1, providers.count());
			assertNull(RT.getIn(providers.get(0), "availableModels"));
		}
	}

	/**
	 * The point of the list: an id OpenAI gives that the catalogue doesn't hold
	 * is one a call to the provider's operation can name.
	 */
	@Test
	void anUncataloguedIdIsListedAndCanBeCalled() throws Exception {
		String uncatalogued = "gpt-fixture-unlisted";
		AVector<ACell> listed = LiveModels.list(LangChainAdapter.provider("openai"), KEY, answering(new ArrayList<>(),
			"{\"object\":\"list\",\"data\":[{\"id\":\"" + uncatalogued + "\",\"object\":\"model\",\"created\":1,\"owned_by\":\"openai\"}]}"));
		String id = ids(listed).get(0);

		Engine engine = TestEngine.ENGINE;
		ACell catalogue = adapter().invokeFuture(engine.venueContext(), MODELS_OP, Maps.of("provider", "openai"))
			.get(10, TimeUnit.SECONDS);
		AVector<ACell> catalogued = RT.ensureVector(RT.getIn(RT.ensureVector(RT.getIn(catalogue, "providers")).get(0), "models"));
		assertFalse(catalogued.contains(Strings.create(id)));

		List<String> called = new java.util.concurrent.CopyOnWriteArrayList<>();
		HttpServer openai = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		openai.createContext("/v1/chat/completions", exchange -> {
			ACell request = convex.core.util.JSON.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			called.add(RT.getIn(request, "model").toString());
			byte[] body = ("{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":0,\"model\":\"" + uncatalogued + "\","
				+ "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
				+ "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}").getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			try (var out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		openai.start();
		try {
			ACell reply = adapter().invokeFuture(engine.venueContext(),
				Maps.of(Strings.create("operation"), Maps.of(Strings.create("adapter"), Strings.create("langchain:openai"))),
				Maps.of("prompt", "hi", "model", id, "apiKey", KEY,
					"url", "http://127.0.0.1:" + openai.getAddress().getPort() + "/v1")).get(10, TimeUnit.SECONDS);

			assertEquals("ok", RT.getIn(reply, "response").toString());
			assertEquals(List.of(uncatalogued), called);
		} finally {
			openai.stop(0);
		}
	}
}
