package covia.adapter;

import java.time.Duration;

import covia.adapter.LangChainAdapter.ModelTuning;
import dev.langchain4j.model.chat.request.ResponseFormat;

/** Builds a provider's model as a call does, on a transport that lets any request through. */
final class ProviderModels {

	private ProviderModels() {}

	static StreamedChatModel model(String provider, String apiKey, String baseUrl, String model, Duration timeout,
			ModelTuning tuning, ResponseFormat responseFormat) {
		return LangChainAdapter.provider(provider).model(new ChatProvider.Call(apiKey, baseUrl, model, timeout, tuning,
			responseFormat, new ModelHttpClientBuilder(request -> {})));
	}

	static StreamedChatModel anthropic(String apiKey, String baseUrl, String model, Duration timeout, ModelTuning tuning) {
		return model("anthropic", apiKey, baseUrl, model, timeout, tuning, null);
	}

	static StreamedChatModel anthropic(String apiKey, String baseUrl, String model, Duration timeout, ModelTuning tuning,
			ResponseFormat responseFormat) {
		return model("anthropic", apiKey, baseUrl, model, timeout, tuning, responseFormat);
	}

	static StreamedChatModel openAi(String apiKey, String baseUrl, String model, Duration timeout, ModelTuning tuning) {
		return model("openai", apiKey, baseUrl, model, timeout, tuning, null);
	}

	static StreamedChatModel ollama(String baseUrl, String model, Duration timeout, ModelTuning tuning) {
		return model("ollama", null, baseUrl, model, timeout, tuning, null);
	}
}
