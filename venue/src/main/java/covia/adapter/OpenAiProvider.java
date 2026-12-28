package covia.adapter;

import java.util.Set;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;

/** OpenAI itself, and any endpoint a caller's {@code url} names under it. */
final class OpenAiProvider extends OpenAiFormatProvider {

	private static final String NO_REASONING = "none";
	private static final Pattern GPT6_NONE = Pattern.compile("(gpt-6(\\.\\d+)?-(terra|luna)|gpt-6-sol)\\b.*", Pattern.CASE_INSENSITIVE);

	OpenAiProvider() {
		super("openai", "https://api.openai.com/v1");
	}

	@Override boolean takesPdf() { return true; }

	/** OpenAI's reasoning models, wherever they are served. */
	private static final Pattern NO_MAX_TOKENS = Pattern.compile("(gpt-[5-9]|o\\d).*", Pattern.CASE_INSENSITIVE);

	/**
	 * OpenAI has deprecated {@code max_tokens} on Chat Completions, and its
	 * reasoning models refuse it. Another endpoint, which a caller's {@code url}
	 * names, may know only the old name.
	 */
	@Override
	String limitName(Call call) {
		return (baseUrl.equals(call.baseUrl()) || NO_MAX_TOKENS.matcher(call.model()).matches()) ? MAX_COMPLETION_TOKENS : MAX_TOKENS;
	}

	/**
	 * Whether a call goes to the Responses API rather than Chat Completions. The
	 * model definition's {@code responsesApi} option decides. Where it says
	 * nothing, a GPT-5 model does at OpenAI's own endpoint, since Chat Completions
	 * gives it tools only with its reasoning off. An endpoint a caller's
	 * {@code url} names may have no Responses API.
	 */
	@Override
	boolean usesResponses(Call call) {
		Boolean stated = call.tuning().options().responsesApi();
		return (stated != null) ? stated : isReasoningModel(call.model()) && baseUrl.equals(call.baseUrl());
	}

	/**
	 * GPT-5 and GPT-6 take temperature and top_p only with their reasoning off.
	 * GPT-6 Astra, and Sol from 6.1 on, refuse to turn it off, so OpenAI answers for those.
	 */
	@Override
	void configure(OpenAiResponsesStreamingChatModel.Builder builder, Call call) {
		boolean sampled = call.tuning().temperature() != null || call.tuning().topP() != null;
		if (sampled && canStopReasoning(call.model())) builder.reasoningEffort(NO_REASONING);
	}

	/** As langchain4j sends it, with the reasoning in the form OpenAI documents for a caller that stores nothing there. */
	@Override
	AMap<AString, ACell> responsesRequest(AMap<AString, ACell> request) {
		return OpenAiResponsesItems.withSealedReasoning(request);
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
	 * GPT-6 models go to the Responses API (openai.json). This check is
	 * deliberately scoped to that prefix rather than applied to every
	 * openai-compatible provider, since {@code reasoning_effort} is an
	 * OpenAI-specific field an arbitrary compatible endpoint (or an older,
	 * non-reasoning model a caller names explicitly) may reject outright.
	 */
	static boolean isReasoningModel(String modelName) {
		return modelName != null && modelName.toLowerCase(java.util.Locale.ROOT).startsWith("gpt-5");
	}

	/** Models that take a reasoning effort of {@code none}. */
	static boolean canStopReasoning(String modelName) {
		return isReasoningModel(modelName) || modelName != null && GPT6_NONE.matcher(modelName).matches();
	}
}
