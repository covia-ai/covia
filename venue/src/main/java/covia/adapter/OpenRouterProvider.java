package covia.adapter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import covia.adapter.LangChainAdapter.ModelTuning;
import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;

/**
 * OpenRouter, which fronts many vendors: model ids are vendor-prefixed, and
 * {@code openrouter/auto} lets the router choose.
 */
final class OpenRouterProvider extends OpenAiFormatProvider {

	OpenRouterProvider() {
		super("openrouter", "https://openrouter.ai/api/v1");
	}

	/** For any model: OpenRouter reads the PDF itself, at a charge, for one that can't. */
	@Override boolean takesPdf() { return true; }

	/** Some of its vendors seal their reasoning, and OpenRouter gives it to a caller that asks. */
	@Override
	void configure(OpenAiResponsesStreamingChatModel.Builder builder, Call call) {
		builder.include(List.of(OpenAiResponsesItems.ENCRYPTED_REASONING));
	}

	/** OpenRouter's prefix on the ids of Anthropic's models. */
	private static final String ANTHROPIC_MODELS = "anthropic/";

	/**
	 * The custom request fields of an OpenRouter call: the caller's
	 * {@code providerOptions}, and for an Anthropic model while caching is on,
	 * Anthropic's top-level automatic {@code cache_control}, which OpenRouter
	 * passes on. Without it OpenRouter caches nothing for Claude; the
	 * OpenAI-format client carries no per-message cache marks. A
	 * {@code cache_control} the caller set is kept (#648).
	 */
	@Override
	Map<String, Object> requestFields(Call call) {
		ModelTuning tuning = call.tuning();
		String model = call.model();
		Map<String, Object> options = tuning.nativeOptions();
		if (!tuning.caching() || model == null || !model.startsWith(ANTHROPIC_MODELS)) return options;
		Map<String, Object> out = (options != null) ? new LinkedHashMap<>(options) : new LinkedHashMap<>();
		Map<String, Object> cacheControl = new LinkedHashMap<>();
		cacheControl.put("type", "ephemeral");
		if (!ModelCallOptions.DEFAULT.cacheTtl().equals(tuning.options().cacheTtl())) {
			cacheControl.put("ttl", tuning.options().cacheTtl());
		}
		out.putIfAbsent("cache_control", cacheControl);
		return out;
	}
}
