package covia.adapter;

import java.util.function.UnaryOperator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.venue.Models;

/**
 * Completes each request to a Responses API: the items of earlier replies go
 * back in order ({@link OpenAiResponsesItems#inOrder}), the call's own request
 * fields are added, since langchain4j takes none for this API, and the provider
 * has the last word. An object such as {@code text} or {@code reasoning} joins
 * the request's own.
 */
final class OpenAiResponsesBody implements ModelHttpClientBuilder.BodyEditor {

	// Names of Chat Completions the Responses API doesn't have
	private static final AString CHAT_EFFORT = Strings.intern("reasoning_effort");
	private static final AString CHAT_OLD_LIMIT = Strings.intern("max_tokens");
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
	private static final String CALL_ID = "call_id";
	private static final AString K_CALL_ID = Strings.intern(CALL_ID);
	private static final AString K_ITEM = Strings.intern("item");

	private final AMap<AString, ACell> fields;
	private final UnaryOperator<AMap<AString, ACell>> provider;

	/**
	 * @param fields the call's own request fields, or null
	 * @param provider the provider's changes to a complete request
	 */
	OpenAiResponsesBody(AMap<AString, ACell> fields, UnaryOperator<AMap<AString, ACell>> provider) {
		this.fields = renamed(fields);
		this.provider = provider;
	}

	@Override
	public String request(String body) {
		AMap<AString, ACell> request = OpenAiResponsesItems.inOrder(RT.ensureMap(JSON.parse(body)));
		String complete = JSON.print(provider.apply(Models.layer(request, fields))).toString();
		JsonNode ordered = inOrderOf(ContinuingProvider.parse(body), ContinuingProvider.parse(complete));
		return (ordered == null) ? complete : ordered.toString();
	}

	/**
	 * {@code now} with the members it shares with {@code was} in the order they
	 * had there, which a map doesn't keep: a model writes its answer in the
	 * order of the schema it is sent.
	 */
	private static JsonNode inOrderOf(JsonNode was, JsonNode now) {
		if (was instanceof ObjectNode before && now instanceof ObjectNode after) {
			ObjectNode ordered = after.objectNode();
			before.fieldNames().forEachRemaining(name -> {
				if (after.has(name)) ordered.set(name, inOrderOf(before.get(name), after.get(name)));
			});
			after.properties().forEach(field -> {
				if (!before.has(field.getKey())) ordered.set(field.getKey(), field.getValue());
			});
			return ordered;
		}
		if (was instanceof ArrayNode before && now instanceof ArrayNode after) {
			for (int i = 0; i < Math.min(before.size(), after.size()); i++) after.set(i, inOrderOf(before.get(i), after.get(i)));
		}
		return now;
	}

	/**
	 * langchain4j tells the calls of a streamed reply apart by their items' ids,
	 * so that of two without one it keeps one. An item without one gets the
	 * id of its call, which every call has.
	 */
	@Override
	public String response(String body) {
		if (!body.contains(CALL_ID)) return body;
		AMap<AString, ACell> event;
		try {
			event = RT.ensureMap(JSON.parse(body));
		} catch (RuntimeException e) {
			return body; // not JSON: whoever reads it next says what is wrong with it
		}
		AMap<AString, ACell> item = (event == null) ? null : RT.ensureMap(event.get(K_ITEM));
		if (item == null || item.get(Fields.ID) != null || item.get(K_CALL_ID) == null) return body;
		return JSON.print(event.assoc(K_ITEM, item.assoc(Fields.ID, item.get(K_CALL_ID)))).toString();
	}

	/**
	 * {@code providerOptions} with the names of Chat Completions that the Responses
	 * API has under another name or in another shape given as it takes them, since
	 * agents saved before their model used it hold the old ones. A field already in
	 * the new form wins. One with no counterpart stays, for the provider to answer.
	 */
	private static AMap<AString, ACell> renamed(AMap<AString, ACell> fields) {
		if (fields == null) return null;
		AMap<AString, ACell> old = Maps.empty();
		if (fields.containsKey(CHAT_EFFORT)) old = old.assoc(K_REASONING, Maps.of(K_EFFORT, fields.get(CHAT_EFFORT)));
		if (fields.containsKey(CHAT_OLD_LIMIT)) old = old.assoc(K_LIMIT, fields.get(CHAT_OLD_LIMIT));
		if (fields.containsKey(CHAT_LIMIT)) old = old.assoc(K_LIMIT, fields.get(CHAT_LIMIT));
		AMap<AString, ACell> text = Maps.empty();
		if (fields.containsKey(K_VERBOSITY)) text = text.assoc(K_VERBOSITY, fields.get(K_VERBOSITY));
		if (fields.containsKey(CHAT_FORMAT)) text = text.assoc(K_FORMAT, unwrapped(fields.get(CHAT_FORMAT), V_JSON_SCHEMA));
		if (!text.isEmpty()) old = old.assoc(K_TEXT, text);
		AMap<AString, ACell> rest = fields.dissoc(CHAT_EFFORT).dissoc(CHAT_OLD_LIMIT).dissoc(CHAT_LIMIT)
			.dissoc(K_VERBOSITY).dissoc(CHAT_FORMAT);
		if (rest.containsKey(K_TOOL_CHOICE)) rest = rest.assoc(K_TOOL_CHOICE, unwrapped(rest.get(K_TOOL_CHOICE), V_FUNCTION));
		return Models.layer(old, rest);
	}

	/** {@code {type: T, T: {…}}}, as Chat Completions nests a schema or a function, with the inner fields beside the type. */
	private static ACell unwrapped(ACell value, AString type) {
		AMap<AString, ACell> inner = type.equals(RT.getIn(value, Fields.TYPE)) ? RT.ensureMap(RT.getIn(value, type)) : null;
		return (inner == null) ? value : inner.assoc(Fields.TYPE, type);
	}
}
