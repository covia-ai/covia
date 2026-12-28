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

/**
 * Mistral, whose API has no {@code stream_options} and checks what it is sent.
 * With reasoning on, a message's {@code content} is a list, of thinking and then
 * text, where OpenAI's format has a string. LangChain4j is given the text, and
 * the list goes back in its place.
 */
final class MistralProvider extends ContinuingProvider {

	private static final String CONTENT = "content";
	/** The list as it came, beside the text put in its place. */
	private static final String LIST = "covia_content";

	private static final AString K_CONTENT = Strings.intern(CONTENT);
	private static final AString K_LIST = Strings.intern(LIST);
	private static final AString K_TYPE = Strings.intern("type");
	private static final AString K_TEXT = Strings.intern("text");
	private static final AString K_THINKING = Strings.intern("thinking");

	MistralProvider() {
		super("mistral", "https://api.mistral.ai/v1");
	}

	@Override boolean takesPdf() { return true; }

	@Override
	void read(ObjectNode response) {
		for (JsonNode choice : response.path("choices")) {
			for (String member : new String[] {"message", "delta"}) {
				if (!(choice.get(member) instanceof ObjectNode message) || !message.path(CONTENT).isArray()) continue;
				JsonNode list = message.get(CONTENT);
				message.set(LIST, list);
				message.put(CONTENT, textOf(list));
			}
		}
	}

	/** The text of a content list, or of content that is text already; "" when there is none. */
	private static String textOf(JsonNode content) {
		if (!content.isArray()) return content.asText("");
		StringBuilder text = new StringBuilder();
		for (JsonNode chunk : content) {
			if (K_TEXT.toString().equals(chunk.path("type").asText())) text.append(chunk.path("text").asText());
		}
		return text.toString();
	}

	/** The content list, as it came. A streamed one is joined from its pieces, the last of which may be plain text. */
	@Override
	AMap<AString, ACell> kept(List<AMap<AString, ACell>> parts) {
		if (parts.stream().noneMatch(part -> part.containsKey(K_LIST))) return null;
		if (parts.size() == 1) return Maps.of(K_CONTENT, parts.get(0).get(K_LIST));
		AVector<ACell> content = Vectors.empty();
		for (AMap<AString, ACell> part : parts) {
			AVector<ACell> list = RT.ensureVector(part.get(K_LIST));
			AString text = RT.ensureString(part.get(K_CONTENT));
			if (list == null) {
				list = (text == null || text.isEmpty()) ? Vectors.empty() : Vectors.of(Maps.of(K_TYPE, K_TEXT, K_TEXT, text));
			}
			for (ACell chunk : list) content = append(content, chunk);
		}
		return Maps.of(K_CONTENT, content);
	}

	/** Adds a chunk, onto the last one when that is the same thinking or text going on. */
	private static AVector<ACell> append(AVector<ACell> content, ACell chunk) {
		AMap<AString, ACell> last = content.isEmpty() ? null : RT.ensureMap(content.get(content.count() - 1));
		AMap<AString, ACell> next = RT.ensureMap(chunk);
		if (last == null || next == null || !(next.get(K_TYPE) instanceof AString type) || !type.equals(last.get(K_TYPE))) {
			return content.conj(chunk);
		}
		ACell joined;
		if (K_TEXT.equals(type)) {
			joined = Strings.create("" + text(last) + text(next));
		} else if (K_THINKING.equals(type)) {
			AVector<ACell> thinking = RT.ensureVector(last.get(K_THINKING));
			if (thinking == null) thinking = Vectors.empty();
			AVector<ACell> more = RT.ensureVector(next.get(K_THINKING));
			if (more != null) for (ACell piece : more) thinking = append(thinking, piece);
			joined = thinking;
		} else {
			return content.conj(chunk);
		}
		// Any other member, such as one that says the thinking is over, is as it was last given
		return content.assoc(content.count() - 1, last.merge(next).assoc(type, joined));
	}

	private static String text(AMap<AString, ACell> chunk) {
		AString text = RT.ensureString(chunk.get(K_TEXT));
		return (text == null) ? "" : text.toString();
	}

	/** Only for a message that still says what it said: the list holds the text too. */
	@Override
	void putBack(ObjectNode message, ObjectNode kept) {
		if (textOf(kept.path(CONTENT)).equals(textOf(message.path(CONTENT)))) message.set(CONTENT, kept.get(CONTENT));
	}

	/** The only tool-call ids some of Mistral's models take. */
	private static final Pattern CALL_ID = Pattern.compile("[A-Za-z0-9]{9}");

	/** Gives {@code member} an id Mistral takes. The same id always becomes the same one, so a call and its result still pair. */
	private static void fitId(ObjectNode of, String member) {
		String id = of.path(member).asText("");
		if (id.isEmpty() || CALL_ID.matcher(id).matches()) return;
		of.put(member, Strings.create(id).getHash().toHexString().substring(0, 9));
	}

	@Override
	void complete(ObjectNode request) {
		request.remove("stream_options");
		replaceFiles(request, data -> request.objectNode().put("type", "document_url").put("document_url", data));
		// Calls the venue wrote itself, or another model made, have ids of other forms
		for (JsonNode message : request.path("messages")) {
			if (message instanceof ObjectNode result) fitId(result, "tool_call_id");
			for (JsonNode call : message.path("tool_calls")) if (call instanceof ObjectNode made) fitId(made, "id");
		}
	}
}
