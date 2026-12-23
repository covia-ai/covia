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

	@Override
	void complete(ObjectNode request) {
		if (request.path("tools").isEmpty() || "disabled".equals(request.path("thinking").path("type").asText())) return;
		for (JsonNode message : request.path("messages")) {
			if (isAssistant(message) && !message.has(REASONING)) ((ObjectNode) message).put(REASONING, "");
		}
	}
}
