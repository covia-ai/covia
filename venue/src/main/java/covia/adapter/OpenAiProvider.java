package covia.adapter;

import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AVector;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;

/** OpenAI itself, and any endpoint a caller's {@code url} names under it. */
final class OpenAiProvider extends OpenAiFormatProvider {

	OpenAiProvider() {
		super("openai", "https://api.openai.com/v1");
	}

	@Override boolean takesPdf() { return true; }

	/**
	 * OpenAI has deprecated {@code max_tokens}, and its reasoning models refuse
	 * it. Another endpoint, which a caller's {@code url} names, may know only
	 * the old name.
	 */
	@Override
	String limitName(Call call) {
		return (baseUrl.equals(call.baseUrl()) || isReasoningModel(call.model())) ? MAX_COMPLETION_TOKENS : MAX_TOKENS;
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
