package covia.adapter;

import java.util.Map;

import covia.adapter.LangChainAdapter.ModelTuning;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

/**
 * A provider that speaks OpenAI's chat completions format and needs nothing
 * more. One that does extends this class.
 */
class OpenAiFormatProvider extends ChatProvider {

	OpenAiFormatProvider(String name, String baseUrl) {
		super(name, baseUrl);
	}

	/** The custom request fields of a call, sent as they are, or null. */
	Map<String, Object> requestFields(Call call) {
		return call.tuning().nativeOptions();
	}

	/** The request's names for a limit on the reply's length. */
	static final String MAX_TOKENS = "max_tokens";
	static final String MAX_COMPLETION_TOKENS = "max_completion_tokens";

	/** Which name this call's limit goes under: {@link #MAX_TOKENS} or {@link #MAX_COMPLETION_TOKENS}. */
	String limitName(Call call) { return MAX_TOKENS; }

	/** The transport for this provider's requests. */
	ModelHttpClientBuilder transport(ModelHttpClientBuilder http) { return http; }

	/** Settings of the provider's own on the streaming model. */
	void configure(OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder builder) {}

	@Override
	StreamedChatModel model(Call call) {
		ModelTuning tuning = call.tuning();
		ModelHttpClientBuilder http = transport(call.http());
		// strictJsonSchema(true) enables OpenAI structured outputs for the
		// response_format path — server-enforced schema conformance on the
		// assistant's text response. This is how typed agent outputs are
		// implemented (see GoalTreeAdapter).
		//
		// strictTools is intentionally NOT enabled. It would force every
		// object in every tool's parameter schema to have additionalProperties:
		// false, which makes polymorphic tool inputs (e.g. agent_request.input
		// or grid_run.input) impossible — strict mode reduces them to {} only.
		// Tool argument validation still happens, just not as strict-mode
		// pre-validation by OpenAI.
		var builder = OpenAiStreamingChatModel.builder()
			.httpClientBuilder(http)
			.apiKey(call.apiKey())
			.baseUrl(call.baseUrl())
			.logRequests(false)
			.logResponses(false)
			.modelName(call.model())
			.timeout(call.timeout())
			.strictJsonSchema(true);
		if (tuning.temperature() != null) builder = builder.temperature(tuning.temperature());
		if (tuning.topP() != null) builder = builder.topP(tuning.topP());
		Map<String, Object> fields = requestFields(call);
		// A limit the caller wrote in the provider's own words is the one sent
		boolean limited = fields != null && (fields.containsKey(MAX_TOKENS) || fields.containsKey(MAX_COMPLETION_TOKENS));
		if (tuning.maxTokens() != null && !limited) {
			builder = MAX_COMPLETION_TOKENS.equals(limitName(call))
				? builder.maxCompletionTokens(tuning.maxTokens()) : builder.maxTokens(tuning.maxTokens());
		}
		if (fields != null) builder = builder.customParameters(fields);
		configure(builder);
		return new StreamedChatModel(builder.build(), OpenAiChatModel.builder().httpClientBuilder(http)
			.apiKey(call.apiKey()).baseUrl(call.baseUrl()).modelName(call.model()).strictJsonSchema(true).maxRetries(0).build(), http::newCall);
	}
}
