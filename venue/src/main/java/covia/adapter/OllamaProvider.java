package covia.adapter;

import covia.adapter.LangChainAdapter.ModelTuning;
import covia.exception.UnsupportedException;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;

/**
 * A local Ollama server, through its own API, or the Responses API it also has.
 * Its Chat Completions are never used.
 */
final class OllamaProvider extends OpenAiFormatProvider {

	OllamaProvider() {
		super("ollama", "http://localhost:11434");
	}

	@Override boolean needsApiKey() { return false; }

	/** The formats it takes from OpenAI are under a path of their own. */
	@Override
	String responsesUrl(Call call) { return call.baseUrl().replaceAll("/+$", "") + "/v1"; }

	@Override
	StreamedChatModel model(Call call) {
		if (usesResponses(call)) return responsesModel(call);
		ModelTuning tuning = call.tuning();
		if (tuning.nativeOptions() != null) {
			throw new UnsupportedException("providerOptions are not supported by the Ollama client");
		}
		var builder = OllamaStreamingChatModel.builder()
			.httpClientBuilder(call.http())
			.baseUrl(call.baseUrl())
			.logRequests(false)
			.logResponses(false)
			.modelName(call.model())
			.timeout(call.timeout());
		if (tuning.temperature() != null) builder = builder.temperature(tuning.temperature());
		if (tuning.topP() != null) builder = builder.topP(tuning.topP());
		return new StreamedChatModel(builder.build(), OllamaChatModel.builder().httpClientBuilder(call.http())
			.baseUrl(call.baseUrl()).modelName(call.model()).maxRetries(0).build(), call.http()::newCall);
	}
}
