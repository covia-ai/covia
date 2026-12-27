package covia.adapter;

import java.util.Map;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;

/**
 * The items of a reply from the Responses API, which may reason, say what it is
 * about to do, reason again and then answer or call tools: which of its
 * messages is the answer ({@link #answer}), and what the provider wants back
 * ({@link #order}). That is every reasoning item, in its place among the
 * messages and calls, and the {@code phase} of each message. A provider may
 * seal its reasoning in {@code encrypted_content}, or give it as text.
 *
 * <p>LangChain4j gives back the first reasoning item only, ahead of all the
 * text and then all the calls. So its attribute for that item carries the whole
 * order through it as JSON, and {@link #inOrder} puts the items where they
 * belong in the request's body, on its way out. The calls stay in the message,
 * and the order goes back only with a message that still says the same. Once
 * LangChain4j keeps the items itself
 * (<a href="https://github.com/langchain4j/langchain4j/issues/7661">#7661</a>)
 * this can go.</p>
 */
final class OpenAiResponsesItems {

	/** LangChain4j's attribute for a message's reasoning, a name it documents as stable. */
	private static final String REASONING_ATTRIBUTE = "encrypted_reasoning";

	/** What a request's {@code include} names to be given sealed reasoning. */
	static final String ENCRYPTED_REASONING = "reasoning.encrypted_content";

	private static final AString V_REASONING = Strings.intern("reasoning");
	private static final AString V_MESSAGE = Strings.intern("message");
	private static final AString V_CALL = Strings.intern("function_call");
	private static final AString V_TEXT = Strings.intern("output_text");
	private static final AString V_FINAL = Strings.intern("final_answer");
	private static final AString V_REFUSAL = Strings.intern("refusal");
	private static final AString K_INPUT = Strings.intern("input");
	private static final AString K_OUTPUT = Strings.intern("output");
	private static final AString K_TEXT = Strings.intern("text");
	private static final AString K_PHASE = Strings.intern("phase");
	private static final AString K_SUMMARY = Strings.intern("summary");
	private static final AString K_ENCRYPTED_CONTENT = Strings.intern("encrypted_content");

	private OpenAiResponsesItems() {}

	// ========== A reply ==========

	/** The order of a reply's items, or null when it holds neither reasoning nor a phase to give back. */
	static AVector<ACell> order(ChatResponse response) {
		AVector<ACell> order = Vectors.empty();
		boolean wanted = false;
		long end = 0; // OpenAI refuses reasoning with nothing after it
		for (ACell item : output(RawResponse.of(response))) {
			ACell type = RT.getIn(item, Fields.TYPE);
			if (V_REASONING.equals(type)) {
				// As it came: providers differ in what they look for on it
				if (isSealed(item) || !items(RT.getIn(item, Fields.CONTENT)).isEmpty()) order = order.conj(item);
				continue;
			}
			if (V_CALL.equals(type)) {
				order = order.conj(Maps.of(Fields.TYPE, V_CALL));
			} else if (V_MESSAGE.equals(type)) {
				AMap<AString, ACell> message = place(item);
				if (text(item).isEmpty()) continue;
				if (message.containsKey(K_PHASE)) wanted = true;
				order = order.conj(message);
			} else {
				continue;
			}
			end = order.count();
		}
		order = order.slice(0, end);
		return (wanted || count(order, V_REASONING) > 0) ? order : null;
	}

	/**
	 * The text of a reply, or null when it has none: its {@code final_answer}
	 * messages, without the commentary before them, which may say the same. A
	 * reply with no such message says all it holds. LangChain4j joins every
	 * message (<a href="https://github.com/langchain4j/langchain4j/issues/6399">#6399</a>).
	 */
	static String answer(ChatResponse response) {
		AVector<ACell> messages = Vectors.empty();
		for (ACell item : output(RawResponse.of(response))) {
			if (!V_MESSAGE.equals(RT.getIn(item, Fields.TYPE))) continue;
			messages = messages.conj(place(item));
		}
		return messages.isEmpty() ? null : answer(messages);
	}

	/** The same from an {@link #order}. */
	private static String answer(AVector<ACell> order) {
		StringBuilder all = new StringBuilder();
		StringBuilder last = new StringBuilder();
		for (ACell item : order) {
			if (!V_MESSAGE.equals(RT.getIn(item, Fields.TYPE))) continue;
			String text = String.valueOf((ACell) RT.getIn(item, K_TEXT));
			all.append(text);
			if (V_FINAL.equals(RT.getIn(item, K_PHASE))) last.append(text);
		}
		return (last.isEmpty() ? all : last).toString();
	}

	/** Whether the provider refused in a response of this API ({@link RawResponse#of}). */
	static boolean refused(ACell response) {
		for (ACell item : output(response)) {
			for (ACell part : items(RT.getIn(item, Fields.CONTENT))) {
				if (V_REFUSAL.equals(RT.getIn(part, Fields.TYPE))) return true;
			}
		}
		return false;
	}

	// ========== The same reply in a later request ==========

	/** Whether what was kept from a reply is an {@link #order}, rather than what its provider gives on another API. */
	static boolean isOrder(AVector<ACell> kept) {
		return !kept.isEmpty() && RT.getIn(kept.get(0), Fields.TYPE) != null;
	}

	/** {@code message} carrying {@code order}, or {@code message} itself when it no longer says what the reply did. */
	static AiMessage carry(AVector<ACell> order, AiMessage message) {
		String text = (message.text() != null) ? message.text() : "";
		int calls = message.hasToolExecutionRequests() ? message.toolExecutionRequests().size() : 0;
		if (count(order, V_CALL) != calls || !LangChainAdapter.stripThinkTags(answer(order)).equals(text)
				|| (calls == 0 && text.isEmpty())) return message;
		return message.toBuilder().attributes(Map.of(REASONING_ATTRIBUTE, JSON.print(order).toString())).build();
	}

	/** {@code request} with the items of each message that carries an order put in it. */
	static AMap<AString, ACell> inOrder(AMap<AString, ACell> request) {
		AVector<ACell> input = items(request.get(K_INPUT));
		AVector<ACell> ordered = Vectors.empty();
		for (long i = 0; i < input.count(); ) {
			ACell item = input.get(i++);
			if (!V_REASONING.equals(RT.getIn(item, Fields.TYPE))) {
				ordered = ordered.conj(item);
				continue;
			}
			// Every reasoning item is one that carry() made. LangChain4j puts the
			// message's text after it, as one item, and then its calls.
			AVector<ACell> order = items(JSON.parse(RT.getIn(item, K_ENCRYPTED_CONTENT).toString()));
			if (i < input.count() && V_MESSAGE.equals(RT.getIn(input.get(i), Fields.TYPE))
					&& count(order, V_MESSAGE) > 0) i++;
			for (ACell place : order) {
				ACell type = RT.getIn(place, Fields.TYPE);
				if (V_CALL.equals(type)) ordered = ordered.conj(input.get(i++));
				else ordered = ordered.conj(V_MESSAGE.equals(type) ? message(place) : place);
			}
		}
		return request.assoc(K_INPUT, ordered);
	}

	/** {@code request} with each reasoning item as OpenAI needs it: sealed, with its summary, and no id, since OpenAI stores no item to find by one. */
	static AMap<AString, ACell> withSealedReasoning(AMap<AString, ACell> request) {
		return each(request, item -> {
			if (!V_REASONING.equals(RT.getIn(item, Fields.TYPE))) return item;
			if (!isSealed(item)) return null;
			ACell summary = RT.getIn(item, K_SUMMARY);
			return Maps.of(Fields.TYPE, V_REASONING, K_ENCRYPTED_CONTENT, RT.getIn(item, K_ENCRYPTED_CONTENT),
				K_SUMMARY, (summary != null) ? summary : Vectors.empty());
		});
	}

	/** {@code request} with the text of each assistant message as a string. */
	static AMap<AString, ACell> withPlainText(AMap<AString, ACell> request) {
		return each(request, item -> LangChainAdapter.ROLE_ASSISTANT.equals(RT.getIn(item, LangChainAdapter.K_ROLE))
			? RT.ensureMap(item).assoc(Fields.CONTENT, Strings.create(text(item))) : item);
	}

	/** {@code request} with every item of its input changed, or left out where {@code change} gives null. */
	private static AMap<AString, ACell> each(AMap<AString, ACell> request, UnaryOperator<ACell> change) {
		AVector<ACell> changed = Vectors.empty();
		for (ACell item : items(request.get(K_INPUT))) {
			ACell now = change.apply(item);
			if (now != null) changed = changed.conj(now);
		}
		return request.assoc(K_INPUT, changed);
	}

	private static boolean isSealed(ACell reasoning) { return RT.getIn(reasoning, K_ENCRYPTED_CONTENT) != null; }

	private static ACell message(ACell place) {
		AMap<AString, ACell> message = Maps.of(Fields.TYPE, V_MESSAGE, LangChainAdapter.K_ROLE, LangChainAdapter.ROLE_ASSISTANT,
			Fields.CONTENT, Vectors.of(Maps.of(Fields.TYPE, V_TEXT, K_TEXT, RT.getIn(place, K_TEXT))));
		ACell phase = RT.getIn(place, K_PHASE);
		return (phase == null) ? message : message.assoc(K_PHASE, phase);
	}

	// ========== Reading ==========

	private static AVector<ACell> output(ACell response) {
		return items(RT.getIn(response, K_OUTPUT));
	}

	private static AVector<ACell> items(ACell value) {
		AVector<ACell> items = RT.ensureVector(value);
		return (items != null) ? items : Vectors.empty();
	}

	/** A message item as an order holds it. */
	private static AMap<AString, ACell> place(ACell message) {
		AMap<AString, ACell> place = Maps.of(Fields.TYPE, V_MESSAGE, K_TEXT, Strings.create(text(message)));
		ACell phase = RT.getIn(message, K_PHASE);
		return (phase == null) ? place : place.assoc(K_PHASE, phase);
	}

	/** What a message item says. */
	private static String text(ACell message) {
		StringBuilder text = new StringBuilder();
		for (ACell part : items(RT.getIn(message, Fields.CONTENT))) {
			if (V_TEXT.equals(RT.getIn(part, Fields.TYPE))) text.append(String.valueOf((ACell) RT.getIn(part, K_TEXT)));
		}
		return text.toString();
	}

	private static long count(AVector<ACell> items, AString type) {
		long n = 0;
		for (ACell item : items) if (type.equals(RT.getIn(item, Fields.TYPE))) n++;
		return n;
	}
}
