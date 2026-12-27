package covia.adapter;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Flow;

import convex.core.data.ACell;
import convex.core.data.Maps;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.CancellationUnsupportedHandle;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;

/**
 * One model call's response as it arrives: how much has come, how it ended,
 * and the connection to close. {@link ModelHttpClientBuilder} writes it from the
 * transport's threads and {@link StreamedChatModel}, waiting for the reply,
 * reads it.
 *
 * <p>Every byte counts as a sign of life, those the provider library ignores
 * included: a comment or a ping sent to keep the connection open says that the
 * provider is still there. A relay may explicitly identify its own downstream
 * disconnect probes, which say nothing about the provider.</p>
 */
final class ModelStream {

	/** What a stream of OpenAI's format sends last. */
	static final String DONE = "[DONE]";
	/** The name of the event with which a provider reports a failure inside a stream. */
	private static final String ERROR_EVENT = "error";
	/** The same in OpenAI's Responses API, once the response has begun. */
	private static final String RESPONSE_FAILED = "response.failed";
	/** What the data of such an event holds where the format gives events no names, as OpenAI's doesn't. */
	private static final String ERROR_MEMBER = "\"error\"";

	/** The header with which a relay says that it marks its own disconnect probes, and the version it follows (MODELS.md §5.3). */
	static final String PROBE_HEADER = "Covia-Relay-Probe";
	static final String PROBE_VERSION = "v1";
	/** The comment line such a relay sends as a probe, reserved on its streams alone. */
	static final String PROBE_LINE = ":covia-relay-probe\n";
	private static final byte[] PROBE = PROBE_LINE.getBytes(StandardCharsets.US_ASCII);

	/** Whether the answer comes through a relay that marks its probes. */
	private volatile boolean marksProbes;
	/** How much of a probe the bytes so far end with, or -1 inside any other line. */
	private int prefix;
	private volatile long received;
	private volatile Flow.Subscription connection;
	private volatile boolean cancelled;
	private volatile boolean closed;
	private volatile boolean done;
	private volatile boolean answering;
	private volatile String error;
	private volatile Runnable onEnd = () -> {};

	private volatile SuccessfulHttpResponse head;
	/** The body so far of an answer that is a document, or has yet to prove a stream, else null.
	 *  Written by one transport thread at a time. */
	private volatile ByteArrayOutputStream body;
	/** Whether the answer says it is a JSON document, which is never read for events. */
	private volatile boolean document;
	private volatile SuccessfulHttpResponse whole;

	// ========== For the caller ==========

	/** Bytes of response received so far. */
	long received() { return received; }

	/** Whether the stream has been read to its end. */
	boolean closed() { return closed; }

	/** Whether the provider marked the end of its stream. */
	boolean done() { return done; }

	/** Whether the stream has been read to its end and held no event at all. */
	boolean empty() { return closed && !answering; }

	/** The failure the provider reported inside the stream, as it sent it, or null. */
	String error() { return error; }

	/** The whole answer of a provider that sent a document where a stream was asked for, else null. */
	SuccessfulHttpResponse whole() { return whole; }

	/** What to run once the stream has ended, however it ended, after the model has seen the end. */
	void onEnd(Runnable action) { onEnd = action; }

	/** Closes the connection to the provider, whether or not it has answered yet. */
	void cancel() {
		cancelled = true;
		Flow.Subscription open = connection;
		if (open != null) open.cancel();
	}

	// ========== For the transport ==========

	void opened(Flow.Subscription subscription) {
		connection = subscription;
		if (cancelled) subscription.cancel();
	}

	void answered(SuccessfulHttpResponse response) {
		head = response;
		marksProbes = hasType(response, "text/event-stream") && response.headers().entrySet().stream()
			.filter(header -> PROBE_HEADER.equalsIgnoreCase(header.getKey()))
			.flatMap(header -> header.getValue().stream())
			.anyMatch(PROBE_VERSION::equals);
		document = hasType(response, "application/json");
		// An answer of any other type is a stream once it holds an event
		if (document || !(hasType(response, "text/event-stream") || hasType(response, "application/x-ndjson"))) {
			body = new ByteArrayOutputStream();
		}
	}

	void event(ServerSentEvent event) {
		answering = true;
		if (DONE.equals(event.data())) done = true;
		body = null;
		String data = event.data();
		String type = (event.event() != null) ? event.event() : failureType(data);
		if (RESPONSE_FAILED.equals(type)) error = failure(data);
		else if (ERROR_EVENT.equals(type) || isError(data)) error = data;
	}

	/** The {@code type} of an event that came without a name, when it may report a failure. */
	private static String failureType(String data) {
		if (data == null || !(data.contains(RESPONSE_FAILED) || data.contains(ERROR_MEMBER))) return null;
		try {
			return String.valueOf((ACell) RT.getIn(JSON.parse(data), Fields.TYPE));
		} catch (RuntimeException e) {
			return null; // not JSON: the model says so itself
		}
	}

	/** The error of a failed response, as other errors come, without the rest of the response it stands in. */
	private static String failure(String data) {
		try {
			ACell error = RT.getIn(JSON.parse(data), "response", Fields.ERROR);
			return (error == null) ? data : JSON.print(Maps.of(Fields.ERROR, error)).toString();
		} catch (RuntimeException e) {
			return data; // not JSON: passed on as it came
		}
	}

	/** Whether an event without a name reports an error: alone, or beside the chunk's other fields, as OpenRouter does. */
	private static boolean isError(String data) {
		if (data == null || !data.contains(ERROR_MEMBER)) return false;
		try {
			return RT.getIn(JSON.parse(data), Fields.ERROR) != null;
		} catch (RuntimeException e) {
			return false; // not JSON: the model says so itself
		}
	}

	/**
	 * The response has been read to its end.
	 *
	 * @return whether it was a stream, whose end the model should be told of
	 */
	boolean close() {
		closed = true;
		ByteArrayOutputStream received = body;
		if (received == null) return true;
		whole = SuccessfulHttpResponse.builder().statusCode(head.statusCode()).headers(head.headers())
			.body(received.toByteArray()).build();
		return false;
	}

	void ended() {
		onEnd.run();
	}

	/** Cancelling goes through {@link #cancel()}, never through a provider's parser. */
	ServerSentEventContext context() {
		return new ServerSentEventContext(new CancellationUnsupportedHandle());
	}

	/** {@code parser}, with every chunk counted first and kept while the answer may be a document. */
	ServerSentEventParser counting(ServerSentEventParser parser) {
		return new ServerSentEventParser() {
			@Override public void parse(java.io.InputStream in, ServerSentEventListener listener) {
				parser.parse(in, listener);
			}
			@Override public Incremental incremental() {
				Incremental events = parser.incremental();
				return new Incremental() {
					@Override public List<ServerSentEvent> feed(ByteBuffer bytes) {
						received += marksProbes ? providerBytes(bytes) : bytes.remaining();
						ByteArrayOutputStream kept = body;
						if (kept != null) {
							byte[] chunk = new byte[bytes.remaining()];
							bytes.duplicate().get(chunk);
							kept.writeBytes(chunk);
						}
						return document ? List.of() : events.feed(bytes);
					}
					@Override public List<ServerSentEvent> flush() {
						return document ? List.of() : events.flush();
					}
				};
			}
		};
	}

	/**
	 * Count the original bytes, excluding only an exact reserved comment line.
	 * A candidate prefix at a line start waits for the next chunk. On mismatch
	 * count all of it. Never consume, copy or alter the parser's input.
	 */
	int providerBytes(ByteBuffer bytes) {
		int count = 0;
		for (int i = bytes.position(); i < bytes.limit(); i++) {
			byte b = bytes.get(i);
			if (prefix >= 0 && b == PROBE[prefix]) {
				if (++prefix == PROBE.length) prefix = 0;
			} else {
				count += 1 + Math.max(0, prefix);
				prefix = b == '\n' ? 0 : -1;
			}
		}
		return count;
	}

	private static boolean hasType(SuccessfulHttpResponse response, String type) {
		return response.headers().entrySet().stream()
			.filter(header -> "content-type".equalsIgnoreCase(header.getKey()))
			.flatMap(header -> header.getValue().stream())
			.anyMatch(value -> value.toLowerCase(Locale.ROOT).startsWith(type));
	}
}
