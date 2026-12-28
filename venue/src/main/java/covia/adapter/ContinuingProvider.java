package covia.adapter;

import java.util.List;
import java.util.function.Function;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

/**
 * A provider of OpenAI's format that wants something back with its replies.
 * What it wants on Chat Completions differs in name and place, so a subclass says which members of
 * a reply those are ({@link #kept}) and how they go back ({@link #putBack}).
 *
 * <p>LangChain4j's model for this format has a place for one string of thinking
 * on a message and for nothing else. What was kept travels through it as that
 * string, JSON in a member named {@value #KEPT}, and is put where the provider
 * looks for it in the request's body, on its way out. The member itself never
 * reaches the provider.</p>
 *
 * <p>A reply of the Responses API gives its items back as any provider's does.</p>
 */
abstract class ContinuingProvider extends OpenAiFormatProvider implements ModelHttpClientBuilder.BodyEditor {

	/** The member that carries what was kept, between LangChain4j and the transport. */
	private static final String KEPT = "covia_kept";

	/** Numbers keep the digits they came with, and a string may be as long as the file it holds. */
	private static final ObjectMapper JSON_BODIES = JsonMapper.builder(JsonFactory.builder()
			.streamReadConstraints(StreamReadConstraints.builder().maxStringLength(Integer.MAX_VALUE).build()).build())
		.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
		.nodeFactory(JsonNodeFactory.withExactBigDecimals(true)).build();

	ContinuingProvider(String name, String baseUrl) {
		super(name, baseUrl);
	}

	/**
	 * What to give back with a reply: members of the assistant message, or null
	 * when there are none.
	 *
	 * @param parts the reply's message, or the pieces it was streamed in
	 */
	abstract AMap<AString, ACell> kept(List<AMap<AString, ACell>> parts);

	/** Puts what {@link #kept} returned onto the assistant message it came from. */
	abstract void putBack(ObjectNode message, ObjectNode kept);

	/** Changes a request once every message holds what was kept from it. */
	void complete(ObjectNode request) {}

	/** Changes a response, or one event of a streamed one, that LangChain4j could not read as it is. */
	void read(ObjectNode response) {}

	// ========== Between the reply and the stored message ==========

	@Override
	final AVector<ACell> continuation(ChatResponse response) {
		AVector<ACell> order = super.continuation(response);
		if (order != null) return order;
		AMap<AString, ACell> kept = kept(RawResponse.messageParts(response));
		return (kept == null) ? null : Vectors.of(kept);
	}

	/** A message that would hold nothing but what was kept is not one the provider takes, so it stays empty. */
	@Override
	final AiMessage resume(AVector<ACell> blocks, AiMessage message) {
		if (OpenAiResponsesItems.isOrder(blocks)) return super.resume(blocks, message);
		AMap<AString, ACell> kept = (blocks.count() == 1) ? RT.ensureMap(blocks.get(0)) : null;
		if (kept == null || (message.text() == null && !message.hasToolExecutionRequests())) return message;
		return message.toBuilder().thinking(JSON.print(kept).toString()).build();
	}

	// ========== At the transport ==========

	@Override
	final void configure(OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder builder) {
		builder.sendThinking(true, KEPT);
	}

	@Override
	final ModelHttpClientBuilder transport(ModelHttpClientBuilder http) {
		return http.editing(this);
	}

	@Override
	public final String request(String body) {
		if (!(parse(body) instanceof ObjectNode request)) return body;
		for (JsonNode message : request.path("messages")) {
			if (!isAssistant(message)) continue;
			JsonNode kept = ((ObjectNode) message).remove(KEPT);
			if (kept != null && parse(kept.asText()) instanceof ObjectNode members) putBack((ObjectNode) message, members);
		}
		complete(request);
		return request.toString();
	}

	@Override
	public final String response(String body) {
		if (!(parse(body) instanceof ObjectNode response)) return body;
		read(response);
		return response.toString();
	}

	/**
	 * Puts a content part of the provider's own where LangChain4j wrote a file
	 * in OpenAI's form.
	 *
	 * @param part makes the part from the file's data URI
	 */
	static void replaceFiles(ObjectNode request, Function<String, ObjectNode> part) {
		for (JsonNode message : request.path("messages")) {
			if (!(message.path("content") instanceof ArrayNode content)) continue;
			for (int i = 0; i < content.size(); i++) {
				if (!"file".equals(content.get(i).path("type").asText())) continue;
				content.set(i, part.apply(content.get(i).path("file").path("file_data").asText()));
			}
		}
	}

	static boolean isAssistant(JsonNode message) {
		return "assistant".equals(message.path("role").asText());
	}

	/** The JSON in {@code text}, or null when it is something else, such as a stream's end mark. */
	static JsonNode parse(String text) {
		if (text == null) return null;
		try {
			return JSON_BODIES.readTree(text);
		} catch (JsonProcessingException e) {
			return null; // whoever reads it next says what is wrong with it
		}
	}
}
