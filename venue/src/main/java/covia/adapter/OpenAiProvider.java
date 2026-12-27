package covia.adapter;

import java.util.Map;
import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.LangChainAdapter.ModelTuning;
import covia.api.Fields;
import covia.venue.Models;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;

/** OpenAI itself, and any endpoint a caller's {@code url} names under it. */
final class OpenAiProvider extends OpenAiFormatProvider {

	private static final String NO_REASONING = "none";
	/** LangChain4j's attribute for a message's reasoning, a name it documents as stable. */
	private static final String REASONING_ATTRIBUTE = "encrypted_reasoning";
	private static final AString V_REASONING = Strings.intern("reasoning");
	private static final AString K_ENCRYPTED_CONTENT = Strings.intern("encrypted_content");
	private static final AString K_SUMMARY = Strings.intern("summary");

	OpenAiProvider() {
		super("openai", "https://api.openai.com/v1");
	}

	/**
	 * Whether a call goes to the Responses API rather than Chat Completions. The
	 * model definition's {@code responsesApi} option decides. Where it says
	 * nothing, a GPT-5 model does at OpenAI's own endpoint, since Chat Completions
	 * gives it tools only with its reasoning off. An endpoint a caller's
	 * {@code url} names may have no Responses API.
	 */
	private boolean usesResponses(Call call) {
		Boolean stated = call.tuning().options().responsesApi();
		return (stated != null) ? stated : isReasoningModel(call.model()) && baseUrl.equals(call.baseUrl());
	}

	@Override
	StreamedChatModel model(Call call) {
		if (!usesResponses(call)) return super.model(call);
		ModelTuning tuning = call.tuning();
		AMap<AString, ACell> fields = RT.ensureMap(tuning.providerOptions());
		if (fields != null) call.http().editing(new AddedFields(fields));
		// GPT-5 takes temperature and top_p only with its reasoning off
		boolean sampled = tuning.temperature() != null || tuning.topP() != null;
		String effort = (sampled && isReasoningModel(call.model())) ? NO_REASONING : null;
		// Each call sends the whole conversation, so OpenAI is told to store none of it
		var streaming = OpenAiResponsesStreamingChatModel.builder().httpClientBuilder(call.http())
			.apiKey(call.apiKey()).baseUrl(call.baseUrl()).modelName(call.model())
			.temperature(tuning.temperature()).topP(tuning.topP()).reasoningEffort(effort)
			.store(false).strictJsonSchema(true).build();
		var documents = OpenAiResponsesChatModel.builder().httpClientBuilder(call.http())
			.apiKey(call.apiKey()).baseUrl(call.baseUrl()).modelName(call.model())
			.store(false).strictJsonSchema(true).build();
		return new StreamedChatModel(streaming, documents, call.http()::newCall);
	}

	/**
	 * The caller's {@code providerOptions} on each request: langchain4j takes none
	 * for this API. An object such as {@code text} or {@code reasoning} joins the
	 * request's own.
	 */
	private record AddedFields(AMap<AString, ACell> fields) implements ModelHttpClientBuilder.BodyEditor {
		@Override public String request(String body) {
			AMap<AString, ACell> request = RT.ensureMap(JSON.parse(body));
			return JSON.print(Models.layer(request, fields)).toString();
		}
		@Override public String response(String body) { return body; }
	}

	// ========== Reasoning ==========

	/** The reasoning of a reply from the Responses API, which OpenAI wants back with the results of the reply's tool calls. */
	@Override
	AVector<ACell> continuation(ChatResponse response) {
		AiMessage message = response.aiMessage();
		String reasoning = message.attribute(REASONING_ATTRIBUTE, String.class);
		if (reasoning == null) return null;
		AMap<AString, ACell> block = Maps.of(Fields.TYPE, V_REASONING, K_ENCRYPTED_CONTENT, Strings.create(reasoning));
		if (message.thinking() != null) block = block.assoc(K_SUMMARY, Strings.create(message.thinking()));
		return Vectors.of(block);
	}

	/** OpenAI refuses reasoning with nothing after it, so a message that says nothing stays empty. */
	@Override
	AiMessage resume(AVector<ACell> blocks, AiMessage message) {
		ACell block = (blocks.count() == 1) ? blocks.get(0) : null;
		AString reasoning = RT.ensureString(RT.getIn(block, K_ENCRYPTED_CONTENT));
		if (reasoning == null || (message.text() == null && !message.hasToolExecutionRequests())) return message;
		AString summary = RT.ensureString(RT.getIn(block, K_SUMMARY));
		return message.toBuilder()
			.thinking((summary != null) ? summary.toString() : null)
			.attributes(Map.of(REASONING_ATTRIBUTE, reasoning.toString()))
			.build();
	}

	/** Chat Completions only: these are that API's parameters, and the Responses model takes no reasoning effort from them. */
	@Override
	ChatRequestParameters parameters(String model, AVector<ACell> messages, Set<Long> cacheMarks, boolean hasTools) {
		if (!hasTools || !isReasoningModel(model)) return null;
		// OpenAI rejects function tools together with a reasoning
		// effort on /v1/chat/completions for the gpt-5.x family
		// ("Function tools with reasoning_effort are not supported
		// for <model> in /v1/chat/completions. To use function
		// tools, use /v1/responses or set reasoning_effort to
		// 'none'.") At OpenAI itself they go to /v1/responses
		// (usesResponses). langchain4j's OpenAiChatModel never sets
		// reasoning_effort itself, but the API defaults it to a
		// non-'none' value server-side whenever it's omitted — so an
		// explicit 'none' here is required, not just a fallback.
		// Scoped to hasTools: a tool-free turn keeps the provider's
		// default reasoning effort.
		return OpenAiChatRequestParameters.builder().reasoningEffort(NO_REASONING).build();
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
