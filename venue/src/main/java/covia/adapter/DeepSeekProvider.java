package covia.adapter;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.venue.Models;

/**
 * DeepSeek, whose models think unless told not to and write it, as text, in
 * {@code reasoning_content}. A request that offers tools is refused with a 400
 * unless every assistant message holds that member. An empty one will do, which
 * is what a message gets that has none of this model's: one another model wrote,
 * or a call the venue made itself.
 */
final class DeepSeekProvider extends ContinuingProvider {

	private static final String REASONING = "reasoning_content";
	private static final AString K_REASONING = Strings.intern(REASONING);

	private static final AString K_THINKING = Strings.intern("thinking");
	private static final AString V_DISABLED = Strings.intern("disabled");
	/** Where the Responses API takes the effort. */
	private static final AString K_SETTINGS = Strings.intern("reasoning");
	private static final AString K_EFFORT = Strings.intern("effort");
	private static final AString V_NONE = Strings.intern("none");

	DeepSeekProvider() {
		super("deepseek", "https://api.deepseek.com/v1");
	}

	@Override
	AMap<AString, ACell> kept(List<AMap<AString, ACell>> parts) {
		StringBuilder reasoning = new StringBuilder();
		for (AMap<AString, ACell> part : parts) {
			AString text = RT.ensureString(part.get(K_REASONING));
			if (text != null) reasoning.append(text);
		}
		return reasoning.isEmpty() ? null : Maps.of(K_REASONING, Strings.create(reasoning.toString()));
	}

	@Override
	void putBack(ObjectNode message, ObjectNode kept) {
		message.setAll(kept);
	}

	// ========== The Responses API ==========

	/** DeepSeek documents its Responses API without the {@code /v1} that its Chat Completions also answers under. */
	@Override
	String responsesUrl(Call call) {
		return baseUrl.equals(call.baseUrl()) ? "https://api.deepseek.com" : call.baseUrl();
	}

	/** Chat Completions' {@code thinking}, when off, is an effort of none here, unless the call names an effort itself. */
	@Override
	AMap<AString, ACell> responsesRequest(AMap<AString, ACell> request) {
		AMap<AString, ACell> changed = super.responsesRequest(request);
		ACell thinking = changed.get(K_THINKING);
		changed = changed.dissoc(K_THINKING);
		boolean off = V_DISABLED.equals(RT.getIn(thinking, Fields.TYPE)) && RT.getIn(changed, K_SETTINGS, K_EFFORT) == null;
		return off ? Models.layer(changed, Maps.of(K_SETTINGS, Maps.of(K_EFFORT, V_NONE))) : changed;
	}

	// ========== Chat Completions ==========

	@Override
	void complete(ObjectNode request) {
		if (request.path("tools").isEmpty() || "disabled".equals(request.path("thinking").path("type").asText())) return;
		for (JsonNode message : request.path("messages")) {
			if (isAssistant(message) && !message.has(REASONING)) ((ObjectNode) message).put(REASONING, "");
		}
	}
}
