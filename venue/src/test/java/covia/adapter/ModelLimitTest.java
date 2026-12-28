package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.exception.UnsupportedException;
import covia.grid.Asset;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.Models;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * {@code maxTokens} reaches each provider under that provider's own name for
 * it, and a setting a provider cannot take is refused before anything is sent
 * and warned about when an agent is configured (MODELS.md §5.3).
 */
public class ModelLimitTest {

	private static final Engine engine = TestEngine.ENGINE;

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

	private String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"; }

	/** The request a provider is sent for a call with these settings, as written. */
	private String sent(String provider, String model, ACell settings) { return sent(provider, model, settings, null); }

	/** The same for a model whose definition has these options. */
	private String sent(String provider, String model, ACell settings, ACell options) {
		requests.clear();
		StreamedChatModel chat = ProviderModels.model(provider, "key", url(), model, Duration.ofSeconds(5),
			LangChainAdapter.extractTuning(settings, Maps.of("options", options)), null);
		assertThrows(RuntimeException.class, () -> LangChainAdapter.callModel(provider, model, chat,
			Vectors.of((ACell) Maps.of("role", "user", "content", "hello")), null, null, Set.of()));
		assertEquals(1, requests.size(), provider);
		return requests.get(0);
	}

	private static final ACell RESPONSES = Maps.of("responsesApi", true);
	private static final List<String> HAVE_RESPONSES = List.of("openai", "xai", "deepseek", "mistral", "openrouter", "ollama");

	private static int count(String text, String part) { return text.split(part, -1).length - 1; }

	@Test
	public void eachProviderIsSentTheLimitUnderItsOwnName() {
		Map<String, String> names = Map.of(
			"anthropic", "max_tokens", "gemini", "max_tokens", "deepseek", "max_tokens",
			"mistral", "max_tokens", "openrouter", "max_tokens", "xai", "max_completion_tokens");
		names.forEach((provider, name) -> {
			String request = sent(provider, "m", Maps.of("maxTokens", 321));
			assertEquals(RT.cvm(321L), RT.getIn(JSON.parse(request), name), provider);
			assertEquals(1, count(request, "321"), request);
		});
		assertEquals(RT.cvm(321L), RT.getIn(JSON.parse(sent("ollama", "m", Maps.of("maxTokens", 321))), "options", "num_predict"));
	}

	@Test
	public void openAiTakesTheNewNameAndOtherEndpointsTheOld() {
		var tuning = LangChainAdapter.extractTuning(Maps.of("maxTokens", 321));
		var own = new ChatProvider.Call("key", "https://api.openai.com/v1", "gpt-4.1", Duration.ofSeconds(5), tuning, null, null);
		var elsewhere = new ChatProvider.Call("key", url(), "local", Duration.ofSeconds(5), tuning, null, null);
		var provider = new OpenAiProvider();
		assertEquals(OpenAiFormatProvider.MAX_COMPLETION_TOKENS, provider.limitName(own));
		assertEquals(OpenAiFormatProvider.MAX_TOKENS, provider.limitName(elsewhere));

		assertEquals(RT.cvm(321L), RT.getIn(JSON.parse(sent("openai", "local", Maps.of("maxTokens", 321))), "max_tokens"));
		ACell reasoning = JSON.parse(sent("openai", "gpt-5.4-mini", Maps.of("maxTokens", 321)));
		assertEquals(RT.cvm(321L), RT.getIn(reasoning, "max_completion_tokens"));
		assertNull(RT.getIn(reasoning, "max_tokens"));
	}

	@Test
	public void aLimitInTheProvidersOwnWordsIsTheOneSent() {
		for (String provider : List.of("anthropic", "openai", "gemini", "xai", "deepseek", "mistral", "openrouter")) {
			String request = sent(provider, "m", Maps.of("maxTokens", 321, "providerOptions", Maps.of("max_tokens", 654)));
			assertEquals(RT.cvm(654L), RT.getIn(JSON.parse(request), "max_tokens"), provider);
			assertEquals(1, count(request, "\"max_tokens\""), request);
			assertEquals(0, count(request, "321"), request);
		}
	}

	@Test
	public void withoutALimitNoneIsSent() {
		for (String provider : List.of("openai", "gemini", "xai", "deepseek", "mistral", "openrouter", "ollama")) {
			String request = sent(provider, "m", Maps.empty());
			assertEquals(0, count(request, "max_tokens") + count(request, "max_completion_tokens") + count(request, "num_predict"), request);
		}
	}

	@Test
	public void theResponsesApiHasOneNameForAll() {
		for (String provider : HAVE_RESPONSES) {
			String request = sent(provider, "m", Maps.of("maxTokens", 321), RESPONSES);
			assertEquals(RT.cvm(321L), RT.getIn(JSON.parse(request), "max_output_tokens"), provider);
			assertEquals(1, count(request, "321"), request);

			for (String own : List.of("max_output_tokens", "max_completion_tokens", "max_tokens")) {
				request = sent(provider, "m", Maps.of("maxTokens", 321, "providerOptions", Maps.of(own, 654)), RESPONSES);
				assertEquals(RT.cvm(654L), RT.getIn(JSON.parse(request), "max_output_tokens"), provider);
				assertEquals(1, count(request, "654"), request);
				assertEquals(0, count(request, "321"), request);
			}
			assertEquals(0, count(sent(provider, "m", Maps.empty(), RESPONSES), "max_output_tokens"), provider);
		}
	}

	private static AMap<AString, ACell> profile(String operation, String model) {
		Asset asset = engine.resolveAsset(Strings.create(operation), engine.venueContext());
		return Models.modelProfile(asset.meta(), Strings.create(model));
	}

	@Test
	public void aSettingTheProviderLacksIsRefusedBeforeAnythingIsSent() {
		ACell input = Maps.of("messages", Vectors.of(Maps.of("role", "user", "content", "hello")), "model", "m", "url", url(),
			"providerOptions", Maps.of("top_k", 5));
		var job = engine.jobs().invokeOperation("v/ops/langchain/ollama", input, engine.venueContext());
		assertThrows(RuntimeException.class, () -> job.awaitResult(5000));
		assertTrue(job.getErrorMessage().contains(OllamaProvider.NO_PROVIDER_OPTIONS), job.getErrorMessage());
		assertTrue(requests.isEmpty());

		// The provider's own class holds to it as well, for a caller past the operation
		assertThrows(UnsupportedException.class, () -> ProviderModels.model("ollama", null, url(), "m", Duration.ofSeconds(5),
			LangChainAdapter.extractTuning(input), null));
	}

	@Test
	public void anAgentGoesOnOnceTheSettingIsCorrected() {
		Engine venue = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ADAPTERS, Maps.of("http", Maps.of("allowedHosts", Vectors.of("127.0.0.1")))));
		Engine.addDemoAssets(venue);
		try {
			anAgentGoesOn(venue);
		} finally {
			venue.close();
		}
	}

	private void anAgentGoesOn(Engine venue) {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("limit-recovers"));
		ACell options = Maps.of("top_k", 5);
		warnings(venue, "v/ops/agent/create", "local", ctx, Maps.of("operation", "v/ops/llmagent/chat", "llmOperation", "v/ops/langchain/ollama",
			"model", "m", "url", url(), "providerOptions", options));
		String refused = chatFailure(venue, ctx);
		assertTrue(refused.contains(OllamaProvider.NO_PROVIDER_OPTIONS), refused);
		assertTrue(requests.isEmpty());

		assertEquals(Vectors.empty(), warnings(venue, "v/ops/agent/update", "local", ctx, Maps.of("providerOptions", null)));
		String answered = chatFailure(venue, ctx); // the stand-in server's own refusal
		assertEquals(1, requests.size(), answered);
	}

	private static String chatFailure(Engine venue, RequestContext ctx) {
		var job = venue.jobs().invokeOperation("v/ops/agent/chat", Maps.of(Fields.AGENT_ID, "local", "message", "hello"), ctx);
		assertThrows(RuntimeException.class, () -> job.awaitResult(10_000));
		return job.getErrorMessage();
	}

	/** The warnings {@code operation} (create or update) gives for an agent with these settings. */
	private static AVector<ACell> warnings(String operation, String agent, RequestContext ctx, ACell config) {
		return warnings(engine, operation, agent, ctx, config);
	}

	private static AVector<ACell> warnings(Engine venue, String operation, String agent, RequestContext ctx, ACell config) {
		ACell result = venue.jobs().invokeOperation(operation,
			Maps.of(Fields.AGENT_ID, agent, Fields.CONFIG, config), ctx).awaitResult(5000);
		AVector<ACell> warnings = RT.ensureVector(RT.getIn(result, Fields.WARNINGS));
		return (warnings == null) ? Vectors.empty() : warnings;
	}

	@Test
	public void configuringAnAgentWarnsOfASettingItsModelLacks() {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("limit-warned"));
		ACell options = Maps.of("top_k", 5);
		String refused = AgentAdapter.MODEL_SETTING_REFUSED.formatted(OllamaProvider.NO_PROVIDER_OPTIONS);

		assertEquals(Vectors.of(refused), warnings("v/ops/agent/create", "local", ctx,
			Maps.of("llmOperation", "v/ops/langchain/ollama", "model", "m", "maxTokens", 100, "providerOptions", options)));
		// The same once it is moved to a model that takes them, and back
		assertEquals(Vectors.empty(), warnings("v/ops/agent/update", "local", ctx, Maps.of("llmOperation", "v/ops/langchain/openai")));
		assertEquals(Vectors.of(refused), warnings("v/ops/agent/update", "local", ctx, Maps.of("llmOperation", "v/ops/langchain/ollama")));
	}

	@Test
	public void configuringAnAgentWarnsOfAValueNoCallWillTake() {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("limit-value"));
		for (ACell bad : List.<ACell>of(Maps.of("maxTokens", 0), Maps.of("temperature", "0.7"), Maps.of("modelOptions", Maps.of("nonsense", 1)))) {
			AMap<AString, ACell> config = RT.ensureMap(bad);
			AVector<ACell> found = warnings("v/ops/agent/create", "bad" + Math.abs(bad.hashCode()), ctx,
				config.assoc(Models.K_LLM_OPERATION, Strings.create("v/ops/langchain/openai")));
			String reason = assertThrows(RuntimeException.class, () -> LangChainAdapter.extractTuning(bad)).getMessage();
			assertEquals(Vectors.of(AgentAdapter.MODEL_SETTING_REFUSED.formatted(reason)), found);
		}
	}

	@Test
	public void configuringAnAgentWarnsOfASettingNewerClaudeModelsRefuse() {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("limit-doubted"));
		ACell reason = RT.getIn(profile("v/ops/langchain/anthropic", "claude-sonnet-5-6"), Models.K_MAY_REFUSE, "temperature");
		AVector<ACell> doubted = Vectors.of(AgentAdapter.MODEL_SETTING_DOUBTED.formatted("temperature", reason));

		assertEquals(doubted, warnings("v/ops/agent/create", "sonnet", ctx,
			Maps.of("llmOperation", "v/models/anthropic/claude-sonnet-5-6", "temperature", 0)));
		assertEquals(Vectors.empty(), warnings("v/ops/agent/create", "haiku", ctx,
			Maps.of("llmOperation", "v/ops/langchain/anthropic", "model", "claude-haiku-4-5", "temperature", 0)));
		assertEquals(Vectors.empty(), warnings("v/ops/agent/create", "openai", ctx,
			Maps.of("llmOperation", "v/ops/langchain/openai", "temperature", 0, "maxTokens", 100)));
	}

	@Test
	public void configuringAnAgentWarnsOfASettingGpt6RefusesWhileItReasons() {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("limit-gpt6"));
		ACell reason = RT.getIn(profile("v/ops/langchain/openai", "gpt-6.2-sol"), Models.K_MAY_REFUSE, "topP");
		assertEquals(Vectors.of(AgentAdapter.MODEL_SETTING_DOUBTED.formatted("topP", reason)), warnings("v/ops/agent/create", "sol", ctx,
			Maps.of("llmOperation", "v/ops/langchain/openai", "model", "gpt-6.2-sol", "topP", 0.5)));
		assertEquals(Vectors.empty(), warnings("v/ops/agent/create", "terra", ctx,
			Maps.of("llmOperation", "v/ops/langchain/openai", "model", "gpt-6.1-terra", "topP", 0.5)));
	}

	@Test
	public void configuringAnAgentWarnsOfATemperatureMistral5Refuses() {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("limit-mistral"));
		ACell reason = RT.getIn(profile("v/ops/langchain/mistral", "mistral-5-flash"), Models.K_MAY_REFUSE, "temperature");
		assertEquals(Vectors.of(AgentAdapter.MODEL_SETTING_DOUBTED.formatted("temperature", reason)), warnings("v/ops/agent/create", "flash", ctx,
			Maps.of("llmOperation", "v/models/mistral/mistral-5-flash", "temperature", 0, "maxTokens", 4000)));
		assertEquals(Vectors.empty(), warnings("v/ops/agent/create", "large", ctx,
			Maps.of("llmOperation", "v/ops/langchain/mistral", "model", "mistral-large-latest", "temperature", 0, "maxTokens", 4000)));
	}

	/** An own definition of a model that {@code serving} serves, on the Responses API. */
	private static String onResponses(String serving) {
		AMap<AString, ACell> meta = engine.resolveAsset(Strings.create(serving)).meta();
		return "a/" + engine.storeAsset(JSON.printPretty(meta.assoc(Models.K_MODEL_FACET, Maps.of(
			Models.K_MODEL_ID, "m", Models.K_MODEL_PROVIDER, serving, "options", RESPONSES))), null).toHexString();
	}

	@Test
	public void configuringAnAgentHeedsTheApiItsModelUses() {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("limit-api"));
		assertEquals(Vectors.empty(), warnings("v/ops/agent/create", "ollama", ctx, Maps.of(
			"llmOperation", onResponses("v/ops/langchain/ollama"), "model", "m", "providerOptions", Maps.of("top_k", 5))));
		assertEquals(Vectors.of(AgentAdapter.MODEL_SETTING_REFUSED.formatted(LangChainAdapter.NO_RESPONSES_API.formatted("gemini"))),
			warnings("v/ops/agent/create", "gemini", ctx, Maps.of("llmOperation", onResponses("v/ops/langchain/gemini"), "model", "m")));
	}
}
