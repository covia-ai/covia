package covia.adapter;

import java.util.Map;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.adapter.LangChainAdapter.ModelTuning;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

/**
 * A provider that speaks OpenAI's formats: Chat Completions, and the Responses
 * API for a model whose definition asks for it ({@link #usesResponses}). One
 * that needs more on either extends this class.
 */
class OpenAiFormatProvider extends ChatProvider {

	OpenAiFormatProvider(String name, String baseUrl) {
		super(name, baseUrl);
	}

	/** The custom request fields of a call, sent as they are, or null. */
	Map<String, Object> requestFields(Call call) {
		return call.tuning().nativeOptions();
	}

	/** The names Chat Completions has had for a limit on the reply's length. */
	static final String MAX_TOKENS = "max_tokens";
	static final String MAX_COMPLETION_TOKENS = "max_completion_tokens";

	/** Which name a call's limit goes under on Chat Completions: {@link #MAX_TOKENS} or {@link #MAX_COMPLETION_TOKENS}. */
	String limitName(Call call) { return MAX_TOKENS; }

	/** The transport for this provider's requests. */
	ModelHttpClientBuilder transport(ModelHttpClientBuilder http) { return http; }

	/** Settings of the provider's own on the streaming model. */
	void configure(OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder builder) {}

	// ========== The Responses API ==========

	@Override
	boolean hasResponsesApi() { return true; }

	/** Whether a call goes to the Responses API: only when the model definition's {@code responsesApi} option says so. */
	boolean usesResponses(Call call) { return Boolean.TRUE.equals(call.tuning().options().responsesApi()); }

	/** The address the Responses API is under. */
	String responsesUrl(Call call) { return call.baseUrl(); }

	/** Settings of the provider's own on the Responses API's model. */
	void configure(OpenAiResponsesStreamingChatModel.Builder builder, Call call) {}

	/**
	 * Changes a request to the Responses API once it is complete. An assistant
	 * message goes out with its text as a string: LangChain4j's list holds a part
	 * that the schemas of Mistral and OpenRouter take only with an id and a status.
	 */
	AMap<AString, ACell> responsesRequest(AMap<AString, ACell> request) {
		return OpenAiResponsesItems.withPlainText(request);
	}

	/** The Responses API's model, which any provider here that has the API uses. */
	final StreamedChatModel responsesModel(Call call) {
		ModelTuning tuning = call.tuning();
		String baseUrl = responsesUrl(call);
		call.http().editing(new OpenAiResponsesBody(RT.ensureMap(RT.cvm(requestFields(call))), this::responsesRequest));
		// Each call sends the whole conversation, so the provider is told to store none of it
		var streaming = OpenAiResponsesStreamingChatModel.builder().httpClientBuilder(call.http())
			.apiKey(call.apiKey()).baseUrl(baseUrl).modelName(call.model())
			.temperature(tuning.temperature()).topP(tuning.topP()).maxOutputTokens(tuning.maxTokens())
			.store(false).strictJsonSchema(true);
		configure(streaming, call);
		// Every setting reaches this one too, with the request
		var documents = OpenAiResponsesChatModel.builder().httpClientBuilder(call.http())
			.apiKey(call.apiKey()).baseUrl(baseUrl).modelName(call.model())
			.store(false).strictJsonSchema(true).build();
		return new StreamedChatModel(streaming.build(), documents, call.http()::newCall);
	}

	// ========== The model ==========

	@Override
	StreamedChatModel model(Call call) {
		if (usesResponses(call)) return responsesModel(call);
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

	// ========== A reply's items, on the Responses API ==========

	/** The answer alone, where the reply also held commentary on the way to it. */
	@Override
	AMap<AString, ACell> report(AMap<AString, ACell> message, ChatResponse response) {
		String answer = OpenAiResponsesItems.answer(response);
		return (answer == null) ? message
			: message.assoc(LangChainAdapter.K_CONTENT, Strings.create(LangChainAdapter.stripThinkTags(answer)));
	}

	/** Only the Responses API gives any, and wants it back in its place among the reply's items. */
	@Override
	AVector<ACell> continuation(ChatResponse response) { return OpenAiResponsesItems.order(response); }

	@Override
	AiMessage resume(AVector<ACell> blocks, AiMessage message) { return OpenAiResponsesItems.carry(blocks, message); }
}
