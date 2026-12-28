package covia.adapter;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import covia.adapter.LangChainAdapter.ModelTuning;
import covia.adapter.LangChainAdapter.NormalisedMessages;
import covia.adapter.agent.AbstractLLMAdapter;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.response.ChatResponse;

/**
 * A model provider: everything that holds for it and not for the others
 * (MODELS.md §5.4). {@link LangChainAdapter} runs a call the same way whoever
 * answers it and asks the provider here wherever they differ, so a provider's
 * rules, field names and exceptions belong in its own subclass.
 */
abstract class ChatProvider {

	/** One call's settings, for the model that will make it. */
	record Call(String apiKey, String baseUrl, String model, Duration timeout, ModelTuning tuning,
			ResponseFormat responseFormat, ModelHttpClientBuilder http) {}

	/** The name operations and catalogue paths use. */
	final String name;
	/** The provider's own endpoint, used when the caller names no url. */
	final String baseUrl;

	ChatProvider(String name, String baseUrl) {
		this.name = name;
		this.baseUrl = baseUrl;
	}

	/** Whether a call without an API key is bound to fail. */
	boolean needsApiKey() { return true; }

	/**
	 * The model that makes a call: a streaming one, with the provider's ordinary
	 * model beside it to read an answer that comes as a plain JSON document, or
	 * to ask unstreamed where streaming is refused.
	 *
	 * <p>LangChain4j's request and response logging stays off: it would put full
	 * prompts and replies in the log.</p>
	 */
	abstract StreamedChatModel model(Call call);

	// ========== The provider's own list of models (MODELS.md §6.1) ==========

	/**
	 * Where the provider lists its models, at its own endpoint and never a
	 * caller's: {@code after} is the place a page left off, or null for the first.
	 * Only a provider that pages reads it.
	 */
	URI modelListUrl(String after) {
		return URI.create(baseUrl + (baseUrl.endsWith("/") ? "" : "/") + "models");
	}

	/** The headers that carry the key on a request for the list. */
	Map<String, String> modelListHeaders(String apiKey) {
		return Map.of("Authorization", "Bearer " + apiKey);
	}

	/** A listed id as a call's {@code model} takes it. */
	String listedModelId(String id) { return id; }

	/** Whether a user message may hold a PDF ({@link LangChainAdapter#toUserContents}). */
	boolean takesPdf() { return false; }

	/** Whether the provider also has OpenAI's Responses API, which a model definition's {@code responsesApi} option asks for. */
	boolean hasResponsesApi() { return false; }

	/** Why the provider can't make a call with these settings, or null when it can. A call asks, and so does whoever configures an agent. */
	String unsupported(ModelTuning tuning) {
		return (Boolean.TRUE.equals(tuning.options().responsesApi()) && !hasResponsesApi())
			? LangChainAdapter.NO_RESPONSES_API.formatted(name) : null;
	}

	/** Whether the response format is fixed on the model rather than set on each request. */
	boolean responseFormatOnModel() { return false; }

	/** Where the messages' system content goes, by the {@code systemMessages} option unless the provider has a form of its own. */
	NormalisedMessages placeSystemMessages(NormalisedMessages sent, ModelCallOptions options, AMap<AString, ACell> profile) {
		return LangChainAdapter.normaliseSystemMessages(sent.messages(), sent.cacheMarks(),
			AbstractLLMAdapter.modelOptionText(profile, LangChainAdapter.OPT_SYSTEM_MESSAGES),
			AbstractLLMAdapter.labelDialect(profile));
	}

	/** Request parameters this call needs beyond its tools and response format, or null. */
	ChatRequestParameters parameters(String model, AVector<ACell> messages, Set<Long> cacheMarks, boolean hasTools) {
		return null;
	}

	/** The assistant message with what the provider reports beside its reply added. */
	AMap<AString, ACell> report(AMap<AString, ACell> message, ChatResponse response) { return message; }

	/**
	 * What the provider wants back with this reply on later calls, in a form
	 * only {@link #resume} reads, or null when there is nothing.
	 */
	AVector<ACell> continuation(ChatResponse response) { return null; }

	/**
	 * {@code message} with what {@link #continuation} kept from it, or
	 * {@code message} itself when that can't be given back as it came.
	 */
	AiMessage resume(AVector<ACell> blocks, AiMessage message) { return message; }
}
