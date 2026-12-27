package covia.adapter;

import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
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

	// Names of Chat Completions the Responses API doesn't have
	private static final AString CHAT_EFFORT = Strings.intern("reasoning_effort");
	private static final AString CHAT_LIMIT = Strings.intern("max_completion_tokens");
	private static final AString CHAT_FORMAT = Strings.intern("response_format");
	// The Responses API's own
	private static final AString K_REASONING = Strings.intern("reasoning");
	private static final AString K_EFFORT = Strings.intern("effort");
	private static final AString K_LIMIT = Strings.intern("max_output_tokens");
	private static final AString K_TEXT = Strings.intern("text");
	private static final AString K_FORMAT = Strings.intern("format");
	private static final AString K_VERBOSITY = Strings.intern("verbosity");
	private static final AString K_TOOL_CHOICE = Strings.intern("tool_choice");
	private static final AString V_JSON_SCHEMA = Strings.intern("json_schema");
	private static final AString V_FUNCTION = Strings.intern("function");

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
		call.http().editing(new RequestBody(renamed(fields)));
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
	 * Completes each request to the Responses API: the items of earlier replies go
	 * back in order, and the caller's {@code providerOptions} are added, since
	 * langchain4j takes none for this API. An object such as {@code text} or
	 * {@code reasoning} joins the request's own.
	 */
	private record RequestBody(AMap<AString, ACell> fields) implements ModelHttpClientBuilder.BodyEditor {
		@Override public String request(String body) {
			AMap<AString, ACell> request = OpenAiResponsesItems.inOrder(RT.ensureMap(JSON.parse(body)));
			return JSON.print(Models.layer(request, fields)).toString();
		}
		@Override public String response(String body) { return body; }
	}

	/**
	 * {@code providerOptions} with the names of Chat Completions that the Responses
	 * API has under another name or in another shape given as it takes them, since
	 * agents saved before their model used it hold the old ones. A field already in
	 * the new form wins. One with no counterpart stays, for OpenAI to refuse by name.
	 */
	static AMap<AString, ACell> renamed(AMap<AString, ACell> fields) {
		if (fields == null) return null;
		AMap<AString, ACell> old = Maps.empty();
		if (fields.containsKey(CHAT_EFFORT)) old = old.assoc(K_REASONING, Maps.of(K_EFFORT, fields.get(CHAT_EFFORT)));
		if (fields.containsKey(CHAT_LIMIT)) old = old.assoc(K_LIMIT, fields.get(CHAT_LIMIT));
		AMap<AString, ACell> text = Maps.empty();
		if (fields.containsKey(K_VERBOSITY)) text = text.assoc(K_VERBOSITY, fields.get(K_VERBOSITY));
		if (fields.containsKey(CHAT_FORMAT)) text = text.assoc(K_FORMAT, unwrapped(fields.get(CHAT_FORMAT), V_JSON_SCHEMA));
		if (!text.isEmpty()) old = old.assoc(K_TEXT, text);
		AMap<AString, ACell> rest = fields.dissoc(CHAT_EFFORT).dissoc(CHAT_LIMIT).dissoc(K_VERBOSITY).dissoc(CHAT_FORMAT);
		if (rest.containsKey(K_TOOL_CHOICE)) rest = rest.assoc(K_TOOL_CHOICE, unwrapped(rest.get(K_TOOL_CHOICE), V_FUNCTION));
		return Models.layer(old, rest);
	}

	/** {@code {type: T, T: {…}}}, as Chat Completions nests a schema or a function, with the inner fields beside the type. */
	private static ACell unwrapped(ACell value, AString type) {
		AMap<AString, ACell> inner = type.equals(RT.getIn(value, Fields.TYPE)) ? RT.ensureMap(RT.getIn(value, type)) : null;
		return (inner == null) ? value : inner.assoc(Fields.TYPE, type);
	}

	// ========== A reply's items ==========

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
