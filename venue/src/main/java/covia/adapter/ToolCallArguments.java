package covia.adapter;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.core.util.JSON;

/**
 * Conversion helpers for provider-neutral tool-call arguments.
 *
 * <p>Covia keeps arguments as structured {@link ACell} values internally.
 * Providers and older persisted conversations may instead supply a JSON
 * string; that representation is parsed on ingress and produced again only
 * when a provider adapter requires it. Malformed provider output remains an
 * {@link AString} so the exact value can be audited and returned to the model
 * alongside the resulting tool error. Providers accept only a JSON object as a
 * call's arguments, so in a request such a value travels inside one
 * ({@link #toProviderJson}).</p>
 */
public final class ToolCallArguments {

	private static final AString K_TOOL_CALLS = Strings.intern("toolCalls");
	private static final AString K_ARGUMENTS = Strings.intern("arguments");

	/** The key a value that is not a JSON object is sent back to a provider under. */
	static final AString K_INVALID_ARGUMENTS = Strings.intern("invalid_arguments");

	/** Arguments that are not JSON; the start of the text follows. */
	static final String NOT_JSON = "Tool arguments are not valid JSON: %s";
	/** Arguments that are JSON but not an object; the start of the value follows. */
	static final String NOT_AN_OBJECT = "Tool arguments must be a JSON object; got: %s";

	/** Arguments with a key twice in one object, where only one value could be kept; the key follows. */
	static final String DUPLICATE_KEY = "Tool arguments give \"%s\" more than once in one object. "
		+ "Send the call again with each key once, and put several values in an array";

	private static final JsonFactory TOKENS = new JsonFactory();

	private ToolCallArguments() {
	}

	/**
	 * Parses a provider or legacy argument value into its canonical ACell form.
	 * Structured values pass through unchanged; absent or blank arguments mean
	 * an empty object. One extra parse is allowed for historically
	 * double-encoded object/array arguments.
	 *
	 * @throws IllegalArgumentException when a string is not valid JSON, or gives a
	 *         key twice in one object
	 */
	public static ACell parse(ACell rawArguments) {
		if (rawArguments == null) return Maps.empty();
		if (!(rawArguments instanceof AString)) return rawArguments;
		String s = rawArguments.toString().trim();
		if (s.isEmpty()) return Maps.empty();
		ACell parsed;
		try {
			parsed = JSON.parse(s);
		} catch (Exception e) {
			throw new IllegalArgumentException(NOT_JSON.formatted(snippet(s)));
		}
		requireKeysOnce(s);
		if (parsed instanceof AString inner) {
			String nested = inner.toString().trim();
			if (!nested.isEmpty() && (nested.charAt(0) == '{' || nested.charAt(0) == '[')) {
				ACell object;
				try {
					object = JSON.parse(nested);
				} catch (Exception ignored) {
					// Keep the once-parsed value. Operation schema validation will
					// report a more useful shape/type error downstream.
					return parsed;
				}
				requireKeysOnce(nested);
				return object;
			}
		}
		return parsed;
	}

	/** Refuses JSON text that gives a key twice in one object: a parser keeps one value and drops the other unseen. */
	private static void requireKeysOnce(String json) {
		Deque<Set<String>> open = new ArrayDeque<>();
		try (JsonParser tokens = TOKENS.createParser(json)) {
			for (JsonToken token; (token = tokens.nextToken()) != null;) {
				if (token == JsonToken.START_OBJECT) open.push(new HashSet<>());
				else if (token == JsonToken.END_OBJECT) open.pop();
				else if (token == JsonToken.FIELD_NAME && !open.peek().add(tokens.currentName())) {
					throw new IllegalArgumentException(DUPLICATE_KEY.formatted(snippet(tokens.currentName())));
				}
			}
		} catch (IOException e) {
			// The venue's own parser has read the text, and says what JSON it takes
		}
	}

	/**
	 * Parses a call's arguments for dispatch. Every tool protocol the venue
	 * speaks makes them an object, so any other value is refused.
	 *
	 * @throws IllegalArgumentException when the arguments are not a JSON object
	 */
	public static AMap<AString, ACell> parseObject(ACell rawArguments) {
		ACell parsed = parse(rawArguments);
		AMap<AString, ACell> object = RT.ensureMap(parsed);
		if (object == null) {
			throw new IllegalArgumentException(NOT_AN_OBJECT.formatted(snippet(JSON.print(parsed).toString())));
		}
		return object;
	}

	/**
	 * Canonicalises valid arguments while retaining malformed strings exactly.
	 */
	public static ACell canonicalOrRaw(ACell rawArguments) {
		try {
			return parse(rawArguments);
		} catch (IllegalArgumentException e) {
			return rawArguments;
		}
	}

	/**
	 * Canonicalises every tool call in an assistant message. This also protects
	 * the agent state contract when a custom Level 3 operation does not use the
	 * built-in LangChain adapter.
	 */
	@SuppressWarnings("unchecked")
	public static ACell canonicaliseAssistantMessage(ACell assistantMessage) {
		if (!(assistantMessage instanceof AMap<?, ?> rawMessage)) return assistantMessage;
		ACell callsCell = RT.getIn(assistantMessage, K_TOOL_CALLS);
		if (!(callsCell instanceof AVector<?> rawCalls)) return assistantMessage;

		AVector<ACell> calls = (AVector<ACell>) rawCalls;
		AVector<ACell> canonicalCalls = calls;
		boolean changed = false;
		for (long i = 0; i < calls.count(); i++) {
			ACell callCell = calls.get(i);
			if (!(callCell instanceof AMap<?, ?> rawCall)) continue;
			ACell arguments = RT.getIn(callCell, K_ARGUMENTS);
			ACell canonical = canonicalOrRaw(arguments);
			if (canonical == arguments) continue;
			AMap<AString, ACell> call = (AMap<AString, ACell>) rawCall;
			canonicalCalls = canonicalCalls.assoc(i, call.assoc(K_ARGUMENTS, canonical));
			changed = true;
		}
		if (!changed) return assistantMessage;
		return ((AMap<AString, ACell>) rawMessage).assoc(K_TOOL_CALLS, canonicalCalls);
	}

	/**
	 * Serialises canonical arguments for a provider API that represents them as
	 * JSON text. The result is always a JSON object: a provider refuses a whole
	 * request, and with it every later turn of the conversation, for one past
	 * call whose arguments are anything else. Legacy text holding an object is
	 * sent as it was; malformed text, and any other value, is sent as the value
	 * of {@link #K_INVALID_ARGUMENTS}, so the model still sees what it wrote
	 * beside the error it was given.
	 */
	public static String toProviderJson(ACell arguments) {
		if (arguments == null) return "{}";
		ACell value = canonicalOrRaw(arguments);
		if (!(value instanceof AMap)) value = Maps.of(K_INVALID_ARGUMENTS, value);
		else if (isObjectText(arguments)) return arguments.toString();
		return JSON.print(value).toString();
	}

	/** Whether this is JSON text of an object itself, not of a string holding one. */
	private static boolean isObjectText(ACell arguments) {
		return (arguments instanceof AString s) && s.toString().stripLeading().startsWith("{");
	}

	private static String snippet(String s) {
		return (s.length() <= 80) ? s : s.substring(0, 77) + "...";
	}
}
