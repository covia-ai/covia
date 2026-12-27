package covia.adapter;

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

/** OpenAI itself, and any endpoint a caller's {@code url} names under it. */
final class OpenAiProvider extends OpenAiFormatProvider {

	OpenAiProvider() {
		super("openai", "https://api.openai.com/v1");
	}

	/** The model on the Responses API, where its {@code responsesApi} option says so, else on Chat Completions. */
	@Override
	StreamedChatModel model(Call call) {
		ModelTuning tuning = call.tuning();
		if (!tuning.options().responsesApi()) return super.model(call);
		AMap<AString, ACell> fields = RT.ensureMap(tuning.providerOptions());
		if (fields != null) call.http().editing(new AddedFields(fields));
		// Each call sends the whole conversation, so OpenAI is told to store none of it
		var streaming = OpenAiResponsesStreamingChatModel.builder().httpClientBuilder(call.http())
			.apiKey(call.apiKey()).baseUrl(call.baseUrl()).modelName(call.model())
			.temperature(tuning.temperature()).topP(tuning.topP())
			.store(false).strictJsonSchema(true).build();
		var documents = OpenAiResponsesChatModel.builder().httpClientBuilder(call.http())
			.apiKey(call.apiKey()).baseUrl(call.baseUrl()).modelName(call.model())
			.store(false).strictJsonSchema(true).build();
		return new StreamedChatModel(streaming, documents, call.http()::newCall);
	}

	/** The caller's {@code providerOptions} on each request: langchain4j takes none for this API. */
	private record AddedFields(AMap<AString, ACell> fields) implements ModelHttpClientBuilder.BodyEditor {
		@Override public String request(String body) {
			AMap<AString, ACell> request = RT.ensureMap(JSON.parse(body));
			return JSON.print(request.merge(fields)).toString();
		}
		@Override public String response(String body) { return body; }
	}

	@Override
	ChatRequestParameters parameters(String model, AVector<ACell> messages, Set<Long> cacheMarks, boolean hasTools) {
		if (!hasTools || !isReasoningModel(model)) return null;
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
