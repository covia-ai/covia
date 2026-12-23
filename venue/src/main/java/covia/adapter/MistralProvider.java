package covia.adapter;

/** Mistral, whose API has no {@code stream_options} and refuses fields it doesn't know. */
final class MistralProvider extends OpenAiFormatProvider {

	MistralProvider() {
		super("mistral", "https://api.mistral.ai/v1");
	}

	@Override
	ModelHttpClientBuilder transport(ModelHttpClientBuilder http) { return http.withoutStreamOptions(); }
}
