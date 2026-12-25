package covia.adapter;

/** xAI, which has deprecated {@code max_tokens}. Its limit leaves a reply's reasoning uncounted. */
final class XaiProvider extends OpenAiFormatProvider {

	XaiProvider() {
		super("xai", "https://api.x.ai/v1");
	}

	@Override String limitName(Call call) { return MAX_COMPLETION_TOKENS; }
}
