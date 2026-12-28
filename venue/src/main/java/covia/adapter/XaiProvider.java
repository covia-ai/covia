package covia.adapter;

import java.util.List;

import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;

/** xAI, whose Chat Completions its docs call deprecated in favour of its Responses API. */
final class XaiProvider extends OpenAiFormatProvider {

	XaiProvider() {
		super("xai", "https://api.x.ai/v1");
	}

	/** xAI has deprecated {@code max_tokens} there too. */
	@Override
	String limitName(Call call) { return MAX_COMPLETION_TOKENS; }

	/** xAI's documentation has a caller that keeps its own history ask for the reasoning to give back. */
	@Override
	void configure(OpenAiResponsesStreamingChatModel.Builder builder, Call call) {
		builder.include(List.of(OpenAiResponsesItems.ENCRYPTED_REASONING));
	}
}
