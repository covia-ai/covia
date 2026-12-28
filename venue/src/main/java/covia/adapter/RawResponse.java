package covia.adapter;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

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
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.anthropic.AnthropicChatResponseMetadata;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatResponseMetadata;
import dev.langchain4j.model.openai.OpenAiResponsesChatResponseMetadata;

/**
 * What a provider said beside its message, in the shape of its unstreamed
 * response: the fields langchain4j has no accessor for, read from what it keeps
 * of the raw response. A streamed response holds the same fields spread over
 * its events.
 */
final class RawResponse {

	private static final AString K_MESSAGE = Strings.intern("message");
	private static final AString K_DELTA = Strings.intern("delta");
	private static final AString K_USAGE = Strings.intern("usage");
	private static final AString K_CHOICES = Strings.intern("choices");
	private static final AString K_RESPONSE = Strings.intern("response");
	private static final AString K_FINISH_REASON = Strings.intern("finish_reason");
	private static final AString K_CONTENT = Strings.intern("content");
	private static final AString K_CONTENT_BLOCK = Strings.intern("content_block");
	private static final AString K_INDEX = Strings.intern("index");
	private static final AString K_THINKING = Strings.intern("thinking");
	private static final AString K_SIGNATURE = Strings.intern("signature");
	/** Anthropic's events that open one block of the content and add to it. */
	private static final String BLOCK_START = "content_block_start";
	private static final String BLOCK_DELTA = "content_block_delta";
	/** Anthropic's events about the message as a whole. */
	private static final String MESSAGE_START = "message_start";
	private static final String MESSAGE_DELTA = "message_delta";

	private RawResponse() {}

	/** The response's own fields, or null when langchain4j kept none. */
	static ACell of(ChatResponse response) {
		if (response.metadata() instanceof AnthropicChatResponseMetadata anthropic) {
			ACell body = body(anthropic.rawHttpResponse());
			return (body != null) ? body : anthropicEvents(anthropic.rawServerSentEvents());
		}
		if (response.metadata() instanceof OpenAiChatResponseMetadata openAi) {
			ACell body = body(openAi.rawHttpResponse());
			return (body != null) ? body : openAiEvents(openAi.rawServerSentEvents());
		}
		if (response.metadata() instanceof OpenAiResponsesChatResponseMetadata responses) {
			ACell body = body(responses.rawHttpResponse());
			return (body != null) ? body : responsesEvents(responses.rawServerSentEvents());
		}
		return null;
	}

	/**
	 * The assistant message of a response in OpenAI's format, with every member
	 * the provider gave it: whole as one part, streamed as the pieces it came in.
	 */
	static List<AMap<AString, ACell>> messageParts(ChatResponse response) {
		if (!(response.metadata() instanceof OpenAiChatResponseMetadata openAi)) return List.of();
		ACell body = body(openAi.rawHttpResponse());
		List<ServerSentEvent> events = openAi.rawServerSentEvents();
		List<AMap<AString, ACell>> parts = new ArrayList<>();
		if (body != null) {
			addPart(parts, body, K_MESSAGE);
		} else if (events != null) {
			for (ServerSentEvent event : events) {
				if (!ModelStream.DONE.equals(event.data())) addPart(parts, JSON.parse(event.data()), K_DELTA);
			}
		}
		return parts;
	}

	private static void addPart(List<AMap<AString, ACell>> parts, ACell response, AString member) {
		AVector<ACell> choices = RT.ensureVector(RT.getIn(response, K_CHOICES));
		AMap<AString, ACell> part = (choices == null || choices.isEmpty()) ? null : RT.ensureMap(RT.getIn(choices.get(0), member));
		if (part != null) parts.add(part);
	}

	/**
	 * The content blocks of Anthropic's message, in order and as the provider gave
	 * them, except that a streamed block has only its thinking and signature put
	 * together. Null when langchain4j kept no raw response.
	 */
	static AVector<ACell> anthropicContent(ChatResponse response) {
		if (!(response.metadata() instanceof AnthropicChatResponseMetadata anthropic)) return null;
		ACell body = body(anthropic.rawHttpResponse());
		if (body != null) return RT.ensureVector(RT.getIn(body, K_CONTENT));
		List<ServerSentEvent> events = anthropic.rawServerSentEvents();
		if (events == null) return null;
		TreeMap<Long, AMap<AString, ACell>> blocks = new TreeMap<>();
		for (ServerSentEvent event : events) {
			boolean starts = BLOCK_START.equals(event.event());
			if (!starts && !BLOCK_DELTA.equals(event.event())) continue;
			ACell data = JSON.parse(event.data());
			CVMLong index = RT.ensureLong(RT.getIn(data, K_INDEX));
			if (index == null) continue;
			if (starts) {
				AMap<AString, ACell> block = RT.ensureMap(RT.getIn(data, K_CONTENT_BLOCK));
				if (block != null) blocks.put(index.longValue(), block);
				continue;
			}
			AMap<AString, ACell> block = blocks.get(index.longValue());
			if (block == null) continue;
			for (AString member : new AString[] {K_THINKING, K_SIGNATURE}) {
				AString piece = RT.ensureString(RT.getIn(data, K_DELTA, member));
				if (piece == null) continue;
				AString before = RT.ensureString(block.get(member));
				block = block.assoc(member, (before == null) ? piece : before.append(piece));
			}
			blocks.put(index.longValue(), block);
		}
		return Vectors.create(blocks.values());
	}

	private static ACell body(SuccessfulHttpResponse raw) {
		return (raw != null && raw.body() != null) ? JSON.parse(raw.body()) : null;
	}

	/**
	 * The message as {@code message_start} opens it, then what each
	 * {@code message_delta} adds: its {@code delta} holds fields of the message,
	 * its {@code usage} replaces the counts it names, and any other field stands.
	 */
	private static ACell anthropicEvents(List<ServerSentEvent> events) {
		if (events == null) return null;
		AMap<AString, ACell> message = Maps.empty();
		for (ServerSentEvent event : events) {
			if (MESSAGE_START.equals(event.event())) {
				message = merge(message, RT.ensureMap(RT.getIn(JSON.parse(event.data()), K_MESSAGE)));
			} else if (MESSAGE_DELTA.equals(event.event())) {
				AMap<AString, ACell> data = RT.ensureMap(JSON.parse(event.data()));
				if (data == null) continue;
				message = merge(message, RT.ensureMap(data.get(K_DELTA)));
				AMap<AString, ACell> usage = RT.ensureMap(message.get(K_USAGE));
				usage = merge((usage != null) ? usage : Maps.empty(), RT.ensureMap(data.get(K_USAGE)));
				message = merge(message, data.dissoc(K_DELTA)).assoc(K_USAGE, usage);
			}
		}
		return message;
	}

	private static AMap<AString, ACell> merge(AMap<AString, ACell> under, AMap<AString, ACell> over) {
		return (over == null) ? under : under.merge(over);
	}

	/** The finish reason of the first choice, which comes in one of the last chunks. */
	private static ACell openAiEvents(List<ServerSentEvent> events) {
		if (events == null) return null;
		for (int i = events.size() - 1; i >= 0; i--) {
			AVector<ACell> choices = RT.ensureVector(RT.getIn(JSON.parse(events.get(i).data()), K_CHOICES));
			ACell reason = (choices == null || choices.isEmpty()) ? null : RT.getIn(choices.get(0), K_FINISH_REASON);
			if (reason != null) return Maps.of(K_CHOICES, Vectors.of(Maps.of(K_FINISH_REASON, reason)));
		}
		return null;
	}

	/** The whole response, which the last event of the Responses API that has one holds. */
	private static ACell responsesEvents(List<ServerSentEvent> events) {
		if (events == null) return null;
		for (int i = events.size() - 1; i >= 0; i--) {
			String data = events.get(i).data();
			ACell response = ModelStream.DONE.equals(data) ? null : RT.getIn(JSON.parse(data), K_RESPONSE);
			if (response != null) return response;
		}
		return null;
	}
}
