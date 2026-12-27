package covia.adapter;

import java.net.URI;
import java.util.List;
import java.util.Map;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.exception.UnavailableException;

/**
 * A provider's own list of the models a key can call (MODELS.md §6.1), asked
 * for at its {@code /models} endpoint. The providers answer in one shape, a
 * {@code data} list of objects with an {@code id}, so one reader serves them
 * all; where they differ is in {@link ChatProvider}.
 *
 * <p>This sends nothing itself: {@link Transport} does, so that whoever calls
 * decides what may be sent and where. A list is whole or it is a failure, which
 * never holds the provider's text: an answer to a refused key can quote it.</p>
 */
final class LiveModels {

	private LiveModels() {}

	static final AString K_LABEL = Strings.intern("label");

	static final String REFUSED = "Provider '%s' did not give its list of models: HTTP %d";
	static final String UNREADABLE = "Provider '%s' gave a list of models that could not be read";
	static final String TOO_LONG = "Provider '%s' gave more than %d pages of models";

	/** A list this long is a provider that pages without end. */
	static final int MAX_PAGES = 20;

	/** A provider's answer to one request. */
	record Reply(int status, String body) {}

	/** Sends one GET and gives the answer, whatever its status. */
	interface Transport {
		Reply get(URI url, Map<String, String> headers);
	}

	/** One page of a list, and where the next starts, or null when this is the last. */
	private record Page(AVector<ACell> models, String next) {}

	/**
	 * Every model {@code provider} lists for {@code apiKey}, in its order, but
	 * those its listing shows to take no chat.
	 *
	 * @return {@code [{id, label}]}, where {@code label} is the provider's name
	 *         for the model, or its id when it gives none
	 * @throws UnavailableException when the provider refuses, or its answer can't be read
	 */
	static AVector<ACell> list(ChatProvider provider, String apiKey, Transport transport) {
		AVector<ACell> models = Vectors.empty();
		String after = null;
		for (int pages = 0; pages < MAX_PAGES; pages++) {
			Reply reply = transport.get(provider.modelListUrl(after), provider.modelListHeaders(apiKey));
			if (reply.status() != 200) {
				throw new UnavailableException(REFUSED.formatted(provider.name, reply.status()));
			}
			Page page = read(provider, reply.body());
			models = models.concat(page.models());
			if (page.next() == null) return models;
			after = page.next();
		}
		throw new UnavailableException(TOO_LONG.formatted(provider.name, MAX_PAGES));
	}

	private static Page read(ChatProvider provider, String body) {
		ACell parsed;
		try {
			parsed = JSON.parse(body);
		} catch (RuntimeException e) {
			throw unreadable(provider);
		}
		AVector<ACell> data = RT.ensureVector(RT.getIn(parsed, "data"));
		if (data == null) throw unreadable(provider);
		AVector<ACell> models = Vectors.empty();
		for (long i = 0; i < data.count(); i++) {
			ACell listed = data.get(i);
			AString id = RT.ensureString(RT.getIn(listed, "id"));
			if (id == null) throw unreadable(provider);
			if (takesChat(listed, id.toString())) models = models.conj(model(provider, listed, id));
		}
		if (!CVMBool.TRUE.equals(RT.getIn(parsed, "has_more"))) return new Page(models, null);
		AString last = RT.ensureString(RT.getIn(parsed, "last_id"));
		if (last == null) throw unreadable(provider);
		return new Page(models, last.toString());
	}

	/**
	 * Marks in the id of a model that takes no chat. OpenAI, xAI and Google list
	 * an id and little else, so the id is all there is to go by; a model this
	 * misses is listed, and fails when called.
	 */
	private static final List<String> NO_CHAT_MARKS = List.of("embed", "whisper", "transcribe", "tts", "dall-e", "moderation");

	/** Whether a listed model can be the {@code model} of a chat call, as far as its listing says. */
	private static boolean takesChat(ACell listed, String id) {
		// Mistral says so itself
		if (CVMBool.FALSE.equals(RT.getIn(listed, "capabilities", "completion_chat"))) return false;
		for (String mark : NO_CHAT_MARKS) {
			if (id.contains(mark)) return false;
		}
		return true;
	}

	/** The fields a provider names a model in, the first it gives winning: Anthropic's, Google's own, then Mistral's and OpenRouter's. */
	private static final List<String> LABEL_FIELDS = List.of("display_name", "displayName", "name");

	private static AMap<AString, ACell> model(ChatProvider provider, ACell listed, AString id) {
		AString callable = Strings.create(provider.listedModelId(id.toString()));
		for (String field : LABEL_FIELDS) {
			AString label = RT.ensureString(RT.getIn(listed, field));
			if (label != null) return Maps.of(Fields.ID, callable, K_LABEL, label);
		}
		return Maps.of(Fields.ID, callable, K_LABEL, callable);
	}

	private static UnavailableException unreadable(ChatProvider provider) {
		return new UnavailableException(UNREADABLE.formatted(provider.name));
	}
}
