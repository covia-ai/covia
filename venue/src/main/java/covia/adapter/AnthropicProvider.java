package covia.adapter;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.LangChainAdapter.ModelTuning;
import covia.adapter.LangChainAdapter.NormalisedMessages;
import covia.adapter.agent.AbstractLLMAdapter;
import covia.adapter.agent.Labels;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.UnsupportedException;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.anthropic.AnthropicChatRequestParameters;
import dev.langchain4j.model.anthropic.AnthropicChatResponseMetadata;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.response.ChatResponse;

import static covia.adapter.LangChainAdapter.K_CONTENT;
import static covia.adapter.LangChainAdapter.K_ROLE;
import static covia.adapter.LangChainAdapter.K_TOKENS;
import static covia.adapter.LangChainAdapter.ROLE_ASSISTANT;
import static covia.adapter.LangChainAdapter.ROLE_SYSTEM;
import static covia.adapter.LangChainAdapter.ROLE_TOOL;
import static covia.adapter.LangChainAdapter.ROLE_USER;

/**
 * Anthropic's Messages API: prompt caching, late system messages, structured
 * output on the model, and the thinking blocks it wants back.
 */
final class AnthropicProvider extends ChatProvider implements ModelHttpClientBuilder.BodyEditor {

	/** The provider {@code output_config} object, shared by structured output and effort. */
	private static final String OUTPUT_CONFIG = "output_config";
	private static final String MAX_TOKENS = "max_tokens";
	// LangChain4j documents these AiMessage attribute names as stable for
	// backward compatibility. Keep the internal mapper out of production code.
	private static final String THINKING_SIGNATURE_ATTRIBUTE = "thinking_signature";
	private static final String REDACTED_THINKING_ATTRIBUTE = "redacted_thinking";
	/**
	 * The signature of a block that stands for several. LangChain4j's message has
	 * room for one thinking block, so more travel through it as that block's text,
	 * in JSON, and {@link #request} puts them in its place on the way out.
	 */
	private static final String SEVERAL = "covia_blocks";
	private static final AString K_THINKING = Strings.intern("thinking");
	private static final AString K_SIGNATURE = Strings.intern("signature");
	private static final AString K_DATA = Strings.intern("data");
	private static final AString V_THINKING = Strings.intern("thinking");
	private static final AString V_REDACTED_THINKING = Strings.intern("redacted_thinking");

	AnthropicProvider() {
		super("anthropic", "https://api.anthropic.com/v1/");
	}

	// ========== The list of models ==========

	/** The version of the API the list is asked for in. */
	private static final String API_VERSION = "2023-06-01";
	/** The most Anthropic gives in one page. */
	private static final int MODEL_LIST_PAGE = 1000;

	/** Anthropic pages its list: a page starts after the last id of the one before. */
	@Override
	URI modelListUrl(String after) {
		String page = baseUrl + "models?limit=" + MODEL_LIST_PAGE;
		return URI.create((after == null) ? page : page + "&after_id=" + URLEncoder.encode(after, StandardCharsets.UTF_8));
	}

	@Override
	Map<String, String> modelListHeaders(String apiKey) {
		return Map.of("x-api-key", apiKey, "anthropic-version", API_VERSION);
	}

	// ========== The model ==========

	@Override boolean takesPdf() { return true; }

	@Override boolean responseFormatOnModel() { return true; }

	/**
	 * Anthropic carries structured output as {@code output_config.format}, the
	 * same object as native options such as {@code output_config.effort}. The
	 * response format is therefore fixed on the model, where it can be merged
	 * with a caller's {@code providerOptions.output_config} — LangChain4j
	 * would otherwise serialise both as separate top-level {@code output_config}
	 * keys. Forced tool choice is not an option: current Claude models reject it.
	 * Plain JSON mode (no schema) has no Anthropic equivalent and is dropped.
	 */
	@Override
	StreamedChatModel model(Call call) {
		ModelTuning tuning = call.tuning();
		ResponseFormat responseFormat = call.responseFormat();
		Map<String, Object> providerOptions = tuning.nativeOptions();
		if (providerOptions != null && (providerOptions.containsKey("compaction")
				|| String.valueOf(providerOptions.get("context_management")).contains("compact_20260112"))) {
			throw new UnsupportedException("compaction" + ModelCallOptions.UPSTREAM_REQUIRED);
		}
		// Thinking blocks are bound only under adaptive thinking: Anthropic refuses
		// block_binding beside any other type (Sonnet 5.5's between_tools, Haiku
		// 5.5's disabled), so a caller that turns thinking off keeps its setting.
		boolean bindThinking = false;
		if (!"provider".equals(tuning.options().thinkingPrefixMismatch())) {
			Map<String, Object> thinking = new LinkedHashMap<>();
			if (providerOptions != null && providerOptions.get("thinking") instanceof Map<?, ?> configured) {
				configured.forEach((k, v) -> thinking.put(String.valueOf(k), v));
			}
			thinking.putIfAbsent("type", "adaptive");
			if ("adaptive".equals(thinking.get("type"))) {
				Map<String, Object> binding = new LinkedHashMap<>();
				if (thinking.get("block_binding") instanceof Map<?, ?> configured) {
					configured.forEach((k, v) -> binding.put(String.valueOf(k), v));
				}
				// Explicit native settings may already be stored on an agent.
				// Model defaults must not replace that caller-selected policy.
				binding.putIfAbsent("prefix_mismatch_behavior", "drop".equals(tuning.options().thinkingPrefixMismatch()) ? "drop_block" : "error");
				thinking.put("block_binding", binding);
				providerOptions = providerOptions == null ? new LinkedHashMap<>() : new LinkedHashMap<>(providerOptions);
				providerOptions.put("thinking", thinking);
				bindThinking = true;
			}
		}
		if (responseFormat != null && responseFormat.jsonSchema() == null) responseFormat = null;
		if (responseFormat != null && providerOptions != null
				&& providerOptions.get(OUTPUT_CONFIG) instanceof Map<?, ?> outputConfig) {
			Map<String, Object> merged = new LinkedHashMap<>();
			outputConfig.forEach((k, v) -> merged.put(String.valueOf(k), v));
			// The mapper LangChain4j itself uses for output_config.format, so
			// both routes send the same schema (additionalProperties: false).
			merged.put("format", Map.of("type", "json_schema",
				"schema", AnthropicMapper.toAnthropicSchema(responseFormat.jsonSchema().rootElement())));
			providerOptions = new LinkedHashMap<>(providerOptions);
			providerOptions.put(OUTPUT_CONFIG, merged);
			responseFormat = null;
		}
		call.http().editing(this);
		AnthropicStreamingChatModel.AnthropicStreamingChatModelBuilder builder = AnthropicStreamingChatModel.builder()
			.httpClientBuilder(call.http())
			.apiKey(call.apiKey())
			.baseUrl(call.baseUrl())
			.logRequests(false)
			.logResponses(false)
			.modelName(call.model())
			.timeout(call.timeout())
			// Anthropic prompt caching is explicit opt-in: mark the system
			// prompt and tool definitions with cache_control (the assembler
			// keeps both stable across calls), and the caller's cacheMarks
			// place the conversation breakpoints — see LangChainAdapter.toChatMessages.
			.cacheSystemMessages(tuning.caching())
			.cacheTools(tuning.caching())
			.cacheTtl(tuning.options().cacheTtl())
			.cacheAutomatically(tuning.caching() && tuning.options().automaticCaching())
			.midConversationSystemMessages(tuning.options().nativeSystemMessages())
			// Thinking is provider continuation state, not assistant content.
			// Ask LangChain4j to retain it so all assistant replies can persist and
			// replay it; providers/models that return none add no state at all.
			.returnThinking(true)
			.sendThinking(true);
		if (bindThinking) builder.beta(ModelCallOptions.BINDING_BETA);
		// Anthropic requires max_tokens on every request. Built-in provider and
		// model operations declare an overridable operation.default; requiring the
		// effective value here also keeps authored operations from silently falling
		// through to langchain4j's hidden 1024-token default (#391).
		if (tuning.maxTokens() == null) {
			throw new ConfigurationException("Anthropic requires an effective maxTokens; "
				+ "declare operation.default.maxTokens or supply maxTokens in the call");
		}
		// The builder always writes max_tokens, so a caller's own is sent through
		// it: as a custom field it would be in the request a second time
		int maxTokens = tuning.maxTokens();
		if (providerOptions != null && providerOptions.get(MAX_TOKENS) instanceof Number own) {
			maxTokens = own.intValue();
			providerOptions = new LinkedHashMap<>(providerOptions);
			providerOptions.remove(MAX_TOKENS);
		}
		builder = builder.maxTokens(maxTokens);
		if (tuning.temperature() != null) builder = builder.temperature(tuning.temperature());
		if (tuning.topP() != null) builder = builder.topP(tuning.topP());
		if (responseFormat != null) builder = builder.responseFormat(responseFormat);
		if (providerOptions != null) builder = builder.customParameters(providerOptions);
		return new StreamedChatModel(builder.build(), AnthropicChatModel.builder().httpClientBuilder(call.http())
			.apiKey(call.apiKey()).baseUrl(call.baseUrl()).modelName(call.model()).maxTokens(tuning.maxTokens()).returnThinking(true).maxRetries(0).build(), call.http()::newCall);
	}

	// ========== System messages and cache marks ==========

	@Override
	NormalisedMessages placeSystemMessages(NormalisedMessages sent, ModelCallOptions options, AMap<AString, ACell> profile) {
		return options.nativeSystemMessages()
			? placeNatively(sent.messages(), sent.cacheMarks(), AbstractLLMAdapter.labelDialect(profile))
			: super.placeSystemMessages(sent, options, profile);
	}

	/** The automatic breakpoint, where the last cache mark needs it ({@link #cachesTailAutomatically}). */
	@Override
	ChatRequestParameters parameters(String model, AVector<ACell> messages, Set<Long> cacheMarks, boolean hasTools) {
		return cachesTailAutomatically(messages, cacheMarks)
			? AnthropicChatRequestParameters.builder().cacheAutomatically(true).build() : null;
	}

	/** Retains the instruction role while placing each batch of late system
	 * messages after its user/tool-result turn, as required by Anthropic. A
	 * batch with no such turn before the next assistant turn or the end, such
	 * as context an agent pins again after its compaction summary, takes the
	 * portable form in place: one user message of {@code [system: …]} elements
	 * in {@code dialect}. The SDK handles the native wire representation.
	 * Canonical history is untouched.
	 *
	 * <p>A cache mark on a late system message sent natively stays on it only
	 * when it ends the request where it was placed, for the call to carry
	 * ({@link #parameters}); otherwise it goes to the message
	 * before it in the caller's order, never forward onto a turn it was moved
	 * after. A batch in the portable form is a user message and takes the mark
	 * itself. A mark on the leading system messages is dropped: the system
	 * prompt takes its own. */
	static NormalisedMessages placeNatively(AVector<ACell> messages, Set<Long> cacheMarks,
			AString dialect) {
		AVector<ACell> out = Vectors.empty();
		List<ACell> pending = new ArrayList<>();
		List<PendingMark> pendingMarks = new ArrayList<>();
		Set<Long> marks = new java.util.LinkedHashSet<>();
		boolean started = false;
		for (long i = 0; i < messages.count(); i++) {
			ACell message = messages.get(i);
			ACell role = RT.getIn(message, K_ROLE);
			if (ROLE_SYSTEM.equals(role) && started) {
				if (cacheMarks.contains(i)) pendingMarks.add(new PendingMark(pending.size(), out.count()));
				pending.add(message);
				continue;
			}
			if (ROLE_ASSISTANT.equals(role) && !pending.isEmpty()) {
				out = flushNativeSystem(out, pending, pendingMarks, marks, false, dialect);
			}
			if (cacheMarks.contains(i) && !ROLE_SYSTEM.equals(role)) marks.add(out.count());
			out = out.conj(message);
			if (!ROLE_SYSTEM.equals(role)) started = true;
		}
		out = flushNativeSystem(out, pending, pendingMarks, marks, true, dialect);
		return new NormalisedMessages(out, marks);
	}

	/** A marked late system message: its place in the pending batch, and how
	 *  many messages had been sent when it arrived. */
	private record PendingMark(int position, long arrival) {}

	/** Sends a pending batch ({@link #appendNativeSystem}) and places its marks
	 *  as {@link #placeNatively} describes. */
	private static AVector<ACell> flushNativeSystem(AVector<ACell> out, List<ACell> pending,
			List<PendingMark> pendingMarks, Set<Long> marks, boolean endsRequest, AString dialect) {
		if (pending.isEmpty()) return out;
		long start = out.count();
		boolean inline = takesInlineSystem(out);
		for (PendingMark mark : pendingMarks) {
			if (!inline) {
				marks.add(start);
			} else if (endsRequest && mark.arrival() == start && mark.position() == pending.size() - 1) {
				marks.add(start + mark.position());
			} else if (mark.arrival() > 0) {
				marks.add(mark.arrival() - 1);
			}
		}
		pendingMarks.clear();
		return appendNativeSystem(out, pending, dialect);
	}

	/** Whether Anthropic takes a system message after these: only after a user turn. */
	private static boolean takesInlineSystem(AVector<ACell> messages) {
		ACell preceding = messages.isEmpty() ? null : RT.getIn(messages.get(messages.count() - 1), K_ROLE);
		return ROLE_USER.equals(preceding) || ROLE_TOOL.equals(preceding);
	}

	/**
	 * Whether a call carries its last cache mark with the
	 * provider's automatic breakpoint: the request ends in a marked system
	 * message sent inline, which LangChain4j gives no {@code cache_control}.
	 * The automatic breakpoint lands on the request's last block and takes the
	 * place of that mark, so the count of breakpoints is unchanged (#726).
	 */
	private static boolean cachesTailAutomatically(AVector<ACell> messages, Set<Long> cacheMarks) {
		if (messages.isEmpty()) return false;
		long last = messages.count() - 1;
		if (!cacheMarks.contains(last) || !ROLE_SYSTEM.equals(RT.getIn(messages.get(last), K_ROLE))) return false;
		for (long i = 0; i < last; i++) {
			if (!ROLE_SYSTEM.equals(RT.getIn(messages.get(i), K_ROLE))) return true;
		}
		return false;   // all system prompt, which takes its own mark
	}

	private static AVector<ACell> appendNativeSystem(AVector<ACell> messages, List<ACell> pending, AString dialect) {
		if (pending.isEmpty()) return messages;
		if (takesInlineSystem(messages)) {
			for (ACell message : pending) messages = messages.conj(message);
		} else {
			// Anthropic takes a system message only after a user turn
			StringBuilder portable = new StringBuilder();
			for (ACell message : pending) {
				AString content = RT.ensureString(RT.getIn(message, K_CONTENT));
				if (portable.length() > 0) portable.append("\n\n");
				portable.append(Labels.wrapSystem(dialect, content != null ? content.toString() : ""));
			}
			messages = messages.conj(Maps.of(K_ROLE, ROLE_USER, K_CONTENT, Strings.create(portable.toString())));
		}
		pending.clear();
		return messages;
	}

	// ========== What a reply reports ==========

	/** Adds the cache counts, and what was done to the request's thinking blocks. */
	@Override
	AMap<AString, ACell> report(AMap<AString, ACell> msg, ChatResponse response) {
		AMap<AString, ACell> tokens = RT.ensureMap(msg.get(K_TOKENS));
		if (tokens == null) tokens = Maps.empty();
		if (response.tokenUsage() instanceof AnthropicTokenUsage cached) {
			Integer read = cached.cacheReadInputTokens();
			Integer write = cached.cacheCreationInputTokens();
			if (read != null && read > 0) tokens = tokens.assoc(Fields.CACHE_READ, CVMLong.create(read));
			if (write != null && write > 0) tokens = tokens.assoc(Fields.CACHE_WRITE, CVMLong.create(write));
		}
		// Diagnostic fields do not yet have typed SDK accessors. The SDK owns
		// transport and all message parsing; read only this report from its public
		// raw-response metadata so prefix-drop policies remain observable.
		if (response.metadata() instanceof AnthropicChatResponseMetadata) {
			ACell raw = RawResponse.of(response);
			ACell transformations = RT.getIn(raw, "input_transformations");
			if (transformations != null) msg = msg.assoc(Strings.intern("inputTransformations"), transformations);
			// The SDK does not yet expose TTL-specific creation counters. Preserve
			// provider measurements; never infer the split from the requested TTL.
			CVMLong fiveMinutes = RT.ensureLong(RT.getIn(raw, "usage", "cache_creation", "ephemeral_5m_input_tokens"));
			CVMLong oneHour = RT.ensureLong(RT.getIn(raw, "usage", "cache_creation", "ephemeral_1h_input_tokens"));
			if (fiveMinutes != null && fiveMinutes.longValue() >= 0) tokens = tokens.assoc(Fields.CACHE_WRITE_5M, fiveMinutes);
			if (oneHour != null && oneHour.longValue() >= 0) tokens = tokens.assoc(Fields.CACHE_WRITE_1H, oneHour);
		}
		return tokens.isEmpty() ? msg : msg.assoc(K_TOKENS, tokens);
	}

	// ========== Thinking blocks ==========

	/**
	 * The thinking blocks, signed and redacted, as they came. LangChain4j joins
	 * several into one, texts and signatures alike, which Anthropic would refuse
	 * as a signature it never gave, so those are read from the raw response.
	 */
	@Override
	AVector<ACell> continuation(ChatResponse response) {
		AVector<ACell> content = RawResponse.anthropicContent(response);
		if (content != null && !sendable(content.stream().filter(AnthropicProvider::isThinking).toList())) return leading(content);
		AiMessage message = response.aiMessage();
		AVector<ACell> blocks = Vectors.empty();
		String thinking = message.thinking();
		Object rawSignature = message.attributes().get(THINKING_SIGNATURE_ATTRIBUTE);
		String signature = (rawSignature instanceof String s) ? s : null;
		if (thinking != null || signature != null) {
			AMap<AString, ACell> block = Maps.of(Fields.TYPE, V_THINKING);
			if (thinking != null) block = block.assoc(K_THINKING, Strings.create(thinking));
			if (signature != null) block = block.assoc(K_SIGNATURE, Strings.create(signature));
			blocks = blocks.conj(block);
		}

		Object rawRedacted = message.attributes().get(REDACTED_THINKING_ATTRIBUTE);
		if (rawRedacted instanceof List<?> redacted) {
			for (Object value : redacted) {
				if (value instanceof String data) {
					blocks = blocks.conj(Maps.of(
						Fields.TYPE, V_REDACTED_THINKING,
						K_DATA, Strings.create(data)));
				}
			}
		}
		return blocks.isEmpty() ? null : blocks;
	}

	/**
	 * The thinking a reply opens with. More follows only the result of a tool that
	 * ran at the provider, which isn't sent back, so that thinking has lost its place.
	 */
	private static AVector<ACell> leading(AVector<ACell> content) {
		AVector<ACell> blocks = Vectors.empty();
		for (ACell block : content) {
			if (!isThinking(block)) break;
			blocks = blocks.conj(block);
		}
		return blocks.isEmpty() ? null : blocks;
	}

	private static boolean isThinking(ACell block) {
		ACell type = RT.getIn(block, Fields.TYPE);
		return V_THINKING.equals(type) || V_REDACTED_THINKING.equals(type);
	}

	/** Whether LangChain4j sends these as they are: at most one thinking block, before any redacted ones. */
	private static boolean sendable(List<ACell> blocks) {
		for (int i = 1; i < blocks.size(); i++) {
			if (!V_REDACTED_THINKING.equals(RT.getIn(blocks.get(i), Fields.TYPE))) return false;
		}
		return true;
	}

	/** Puts blocks that travelled as one back in its place. */
	@Override
	public String request(String body) {
		if (!body.contains(SEVERAL) || !(ContinuingProvider.parse(body) instanceof ObjectNode request)) return body;
		for (JsonNode message : request.path("messages")) {
			if (!ContinuingProvider.isAssistant(message) || !(message.get("content") instanceof ArrayNode content)) continue;
			for (int i = 0; i < content.size(); i++) {
				JsonNode block = content.get(i);
				if (!SEVERAL.equals(block.path("signature").asText())) continue;
				if (!(ContinuingProvider.parse(block.path("thinking").asText()) instanceof ArrayNode blocks)) continue;
				content.remove(i);
				for (JsonNode one : blocks) content.insert(i++, one);
				break;
			}
		}
		return request.toString();
	}

	@Override
	public String response(String body) { return body; }

	@Override
	AiMessage resume(AVector<ACell> blocks, AiMessage message) {
		if (!sendable(blocks)) {
			for (ACell block : blocks) if (!isThinking(block)) return message;
			Map<String, Object> attributes = new LinkedHashMap<>(message.attributes());
			attributes.put(THINKING_SIGNATURE_ATTRIBUTE, SEVERAL);
			return message.toBuilder().thinking(JSON.print(blocks).toString()).attributes(attributes).build();
		}
		String thinking = null;
		String signature = null;
		List<String> redacted = new ArrayList<>();
		for (long i = 0; i < blocks.count(); i++) {
			ACell block = blocks.get(i);
			AString type = RT.ensureString(RT.getIn(block, Fields.TYPE));
			if (V_THINKING.equals(type)) {
				AString text = RT.ensureString(RT.getIn(block, K_THINKING));
				AString sig = RT.ensureString(RT.getIn(block, K_SIGNATURE));
				if ((text == null || text.toString().isBlank()) && (sig == null || sig.toString().isBlank())) return message;
				thinking = text == null ? "" : text.toString();
				signature = (sig != null) ? sig.toString() : null;
				// Two signatures joined, as earlier versions kept them. Anthropic refuses
				// that, and takes a message without its thinking
				if (signature != null && signature.contains("\n")) return message;
			} else if (V_REDACTED_THINKING.equals(type)) {
				AString data = RT.ensureString(RT.getIn(block, K_DATA));
				if (data == null) return message;
				redacted.add(data.toString());
			} else {
				return message;
			}
		}
		if (thinking == null && redacted.isEmpty()) return message;

		Map<String, Object> attributes = new LinkedHashMap<>(message.attributes());
		if (signature != null) attributes.put(THINKING_SIGNATURE_ATTRIBUTE, signature);
		if (!redacted.isEmpty()) attributes.put(REDACTED_THINKING_ATTRIBUTE, List.copyOf(redacted));
		return message.toBuilder()
			.thinking(thinking)
			.attributes(attributes)
			.build();
	}
}
