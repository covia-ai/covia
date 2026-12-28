package covia.adapter;

import java.util.List;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.agent.ToolCallIds;

/**
 * Gemini, through Google's endpoint for OpenAI's format. From Gemini 3 on, the
 * first tool call of a reply carries a signature in {@code extra_content}, and
 * a request is refused with a 400 when a call of the turn in progress comes back
 * without it. A call that never had one, because another model or the venue made
 * it, takes the value Google documents for such calls.
 *
 * @see <a href="https://ai.google.dev/gemini-api/docs/thought-signatures">Thought signatures</a>
 */
final class GeminiProvider extends ContinuingProvider {

	private static final String TOOL_CALLS = "tool_calls";
	private static final String EXTRA = "extra_content";
	private static final String GOOGLE = "google";
	private static final String SIGNATURE = "thought_signature";
	/** What Google takes in place of the signature of a call Gemini did not make. */
	private static final String UNSIGNED = "skip_thought_signature_validator";
	/** Models from before signatures. */
	private static final Pattern NEVER_SIGNS = Pattern.compile("(models/)?gemini-[12]\\b.*");

	private static final AString K_TOOL_CALLS = Strings.intern(TOOL_CALLS);
	private static final AString K_EXTRA = Strings.intern(EXTRA);
	private static final AString K_ID = Strings.intern("id");

	GeminiProvider() {
		super("gemini", "https://generativelanguage.googleapis.com/v1beta/openai/");
	}

	/** What Google's list puts before each id; the catalogue's ids and a call's {@code model} go without it. */
	private static final String LISTED_PREFIX = "models/";

	@Override
	String listedModelId(String id) {
		return id.startsWith(LISTED_PREFIX) ? id.substring(LISTED_PREFIX.length()) : id;
	}

	@Override boolean takesPdf() { return true; }

	/** Google's docs for OpenAI's formats describe Chat Completions alone. */
	@Override
	boolean hasResponsesApi() { return false; }

	/** Each call's {@code extra_content}, under the id the call is stored with. */
	@Override
	AMap<AString, ACell> kept(List<AMap<AString, ACell>> parts) {
		AVector<ACell> kept = Vectors.empty();
		AString id = null;
		for (AMap<AString, ACell> part : parts) {
			AVector<ACell> calls = RT.ensureVector(part.get(K_TOOL_CALLS));
			if (calls == null) continue;
			for (ACell call : calls) {
				AString named = RT.ensureString(RT.getIn(call, K_ID));
				if (named != null) id = ToolCallIds.normalise(named);
				ACell extra = RT.getIn(call, K_EXTRA);
				if (id != null && extra != null) kept = kept.conj(Maps.of(K_ID, id, K_EXTRA, extra));
			}
		}
		return kept.isEmpty() ? null : Maps.of(K_TOOL_CALLS, kept);
	}

	@Override
	void putBack(ObjectNode message, ObjectNode kept) {
		for (JsonNode call : message.path(TOOL_CALLS)) {
			for (JsonNode from : kept.path(TOOL_CALLS)) {
				if (call.path("id").equals(from.path("id"))) ((ObjectNode) call).set(EXTRA, from.get(EXTRA));
			}
		}
	}

	@Override
	void complete(ObjectNode request) {
		// Google's endpoint refuses OpenAI's file part, and reads a PDF given as an image is
		replaceFiles(request, data -> {
			ObjectNode part = request.objectNode().put("type", "image_url");
			part.putObject("image_url").put("url", data);
			return part;
		});
		if (NEVER_SIGNS.matcher(request.path("model").asText()).matches()) return;
		for (JsonNode message : request.path("messages")) {
			JsonNode calls = message.path(TOOL_CALLS);
			if (calls.isEmpty() || isSigned(calls)) continue;
			((ObjectNode) calls.get(0)).withObject("/" + EXTRA + "/" + GOOGLE).put(SIGNATURE, UNSIGNED);
		}
	}

	private static boolean isSigned(JsonNode calls) {
		for (JsonNode call : calls) {
			if (call.path(EXTRA).path(GOOGLE).has(SIGNATURE)) return true;
		}
		return false;
	}
}
