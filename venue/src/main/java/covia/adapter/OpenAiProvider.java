package covia.adapter;

import java.util.Map;
import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.LangChainAdapter.ModelTuning;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;

/**
 * OpenAI itself, and any endpoint a caller's {@code url} names under it, through
 * the API the model's {@code api} option names: Chat Completions, or Responses,
 * which some models need for tool calls (MODELS.md §5.3).
 */
final class OpenAiProvider extends OpenAiFormatProvider {

	OpenAiProvider() {
		super("openai", "https://api.openai.com/v1");
	}

	@Override
	StreamedChatModel model(Call call) {
		return usesResponses(call.tuning().options()) ? responsesModel(call) : super.model(call);
	}

	private static boolean usesResponses(ModelCallOptions options) {
		return ModelCallOptions.API_RESPONSES.equals(options.api());
	}

	/** The Responses model, whose schemas are strict and whose tools are not, as in {@link OpenAiFormatProvider#model}. */
	private static StreamedChatModel responsesModel(Call call) {
		ModelTuning tuning = call.tuning();
		ModelHttpClientBuilder http = call.http();
		AMap<AString, ACell> fields = RT.ensureMap(tuning.providerOptions());
		if (fields != null) http = http.editing(new AddedFields(fields));
		// Every call sends the whole conversation, so OpenAI needs to keep none
		// of it, which this API would do unless told not to.
		var streaming = OpenAiResponsesStreamingChatModel.builder()
			.httpClientBuilder(http)
			.apiKey(call.apiKey())
			.baseUrl(call.baseUrl())
			.modelName(call.model())
			.store(false)
			.strictJsonSchema(true)
			.strictTools(false);
		var documents = OpenAiResponsesChatModel.builder()
			.httpClientBuilder(http)
			.apiKey(call.apiKey())
			.baseUrl(call.baseUrl())
			.modelName(call.model())
			.store(false)
			.strictJsonSchema(true)
			.strictTools(false);
		if (tuning.temperature() != null) {
			streaming.temperature(tuning.temperature());
			documents.temperature(tuning.temperature());
		}
		if (tuning.topP() != null) {
			streaming.topP(tuning.topP());
			documents.topP(tuning.topP());
		}
		return new StreamedChatModel(streaming.build(), documents.build(), http::newCall);
	}

	/**
	 * Puts the caller's {@code providerOptions} in each request. This API keeps
	 * related settings in one object, so {@code text.verbosity} has to join the
	 * {@code text.format} that langchain4j writes rather than replace it.
	 */
	private record AddedFields(AMap<AString, ACell> fields) implements ModelHttpClientBuilder.BodyEditor {
		@Override public String request(String body) {
			AMap<AString, ACell> request = RT.ensureMap(JSON.parse(body));
			for (Map.Entry<AString, ACell> field : fields.entrySet()) {
				AMap<AString, ACell> under = RT.ensureMap(request.get(field.getKey()));
				AMap<AString, ACell> over = RT.ensureMap(field.getValue());
				boolean joins = under != null && over != null;
				request = request.assoc(field.getKey(), joins ? under.merge(over) : field.getValue());
			}
			return JSON.print(request).toString();
		}
		@Override public String response(String body) { return body; }
	}

	@Override
	ChatRequestParameters parameters(String model, ModelCallOptions options, AVector<ACell> messages,
			Set<Long> cacheMarks, boolean hasTools) {
		if (!hasTools || usesResponses(options) || !isReasoningModel(model)) return null;
		// OpenAI rejects function tools together with a reasoning
		// effort on /v1/chat/completions for the gpt-5.x family
		// ("Function tools with reasoning_effort are not supported
		// for <model> in /v1/chat/completions. To use function
		// tools, use /v1/responses or set reasoning_effort to
		// 'none'.") langchain4j's OpenAiChatModel never sets
		// reasoning_effort itself, but the API defaults it to a
		// non-'none' value server-side whenever it's omitted — so an
		// explicit 'none' here is required, not just a fallback.
		// Scoped to hasTools: a tool-free turn keeps the provider's
		// default reasoning effort.
		return OpenAiChatRequestParameters.builder().reasoningEffort("none").build();
	}

	/**
	 * OpenAI's gpt-5.x family are reasoning models: {@code /v1/chat/completions}
	 * defaults their reasoning effort to a non-'none' value whenever the
	 * request omits it, which OpenAI rejects together with function tools
	 * (see {@link #parameters}).
	 * Every model this adapter's catalog recommends for {@code provider:
	 * "openai"} is gpt-5.x (openai.json / HostedProvider "openai"); this check
	 * is deliberately scoped to that prefix rather than applied to every
	 * openai-compatible provider, since {@code reasoning_effort} is an
	 * OpenAI-specific field an arbitrary compatible endpoint (or an older,
	 * non-reasoning model a caller names explicitly) may reject outright.
	 */
	static boolean isReasoningModel(String modelName) {
		return modelName != null && modelName.toLowerCase(java.util.Locale.ROOT).startsWith("gpt-5");
	}
}
