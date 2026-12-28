package covia.venue.relay;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.MapEntry;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.venue.socket.SocketConnection;

/**
 * What the two sides of a relay say to each other (RELAY.md, On the wire): JSON
 * objects, the same ones over a WebSocket and a poll.
 *
 * <p>Over a WebSocket a request or an answer goes in pieces. The first has
 * everything but the body, each has some of the body, and every one but the last
 * says there are {@code more}. So no message is large: one long answer does not
 * keep the others, or the pings, waiting.</p>
 */
final class RelayWire {

	static final CVMLong VERSION = CVMLong.ONE;
	/** Names the process that opens a link, so a restarted one is told from one that came back. */
	static final String PROCESS = "Covia-Relay-Process";
	static final Pattern PROCESS_FORM = Pattern.compile("[A-Za-z0-9-]{8,64}");

	// What the public side closes a link with
	static final int STOPPING = 4000, RENEW = 4001, REPLACED = 4002, DROPPED = 4003, NOT_READY = 4004;

	/** How long an open WebSocket has to carry the other side's first word. */
	static final long SETTLE_MILLIS = 10_000;

	static final String MALFORMED = "The other side of the relay sent a message that is not in the relay's form";

	/** The most characters of a body in one message. */
	static final int PIECE = 64 * 1024;
	/** The longest message: a piece whose every character is escaped, with room for headers. */
	static final int MAX_MESSAGE = 1 << 20;

	/** How many times its limit on calls a side may have arriving: room for a relay with a higher one. */
	private static final int MAX_ARRIVING = 4;

	private RelayWire() {}

	static AMap<AString, ACell> ready() { return Maps.of(Fields.READY, CVMBool.TRUE, Fields.VERSION, VERSION); }

	static boolean isReady(AMap<AString, ACell> message) {
		if (!CVMBool.TRUE.equals(message.get(Fields.READY))) return false;
		if (!VERSION.equals(message.get(Fields.VERSION))) throw new InvalidInputException(MALFORMED);
		return true;
	}

	static AMap<AString, ACell> parse(String text) {
		AMap<AString, ACell> message;
		try {
			message = RT.ensureMap(JSON.parse(text));
		} catch (RuntimeException e) { // not JSON: what it says stays out of the refusal
			message = null;
		}
		if (message == null) throw new InvalidInputException(MALFORMED);
		return message;
	}

	static String print(AMap<AString, ACell> message) { return JSON.print(message).toString(); }

	// ---- requests and answers ----

	static AMap<AString, ACell> head(RelayRequest request) {
		return Maps.of(Fields.KIND, Strings.create(request.kind()), Fields.METHOD, Strings.create(request.method()),
			Fields.HEADERS, headers(request.headers()));
	}

	static AMap<AString, ACell> head(RelayAnswer answer) {
		return Maps.of(Fields.STATUS, CVMLong.create(answer.status()), Fields.HEADERS, headers(answer.headers()));
	}

	static AMap<AString, ACell> whole(AString id, AMap<AString, ACell> head, String body) {
		return head.assoc(Fields.ID, id).assoc(Fields.BODY, Strings.create(body));
	}

	static AString id(AMap<AString, ACell> message) {
		AString id = RT.ensureString(message.get(Fields.ID));
		if (id == null) throw new InvalidInputException(MALFORMED);
		return id;
	}

	static RelayRequest request(AMap<AString, ACell> head, String body) {
		return new RelayRequest(text(head, Fields.KIND), text(head, Fields.METHOD), headers(head), body);
	}

	static RelayAnswer answer(AMap<AString, ACell> head, String body) {
		if (!(head.get(Fields.STATUS) instanceof CVMLong status) || status.longValue() < 100 || status.longValue() > 599) {
			throw new InvalidInputException(MALFORMED);
		}
		return new RelayAnswer((int) status.longValue(), headers(head), body);
	}

	private static String text(AMap<AString, ACell> message, AString field) {
		AString value = RT.ensureString(message.get(field));
		if (value == null) throw new InvalidInputException(MALFORMED);
		return value.toString();
	}

	static AString body(AMap<AString, ACell> message) {
		ACell body = message.get(Fields.BODY);
		if (body == null) return Strings.EMPTY;
		if (!(body instanceof AString text)) throw new InvalidInputException(MALFORMED);
		return text;
	}

	private static AMap<AString, ACell> headers(Map<String, String> headers) {
		AMap<AString, ACell> out = Maps.empty();
		for (var header : headers.entrySet()) {
			out = out.assoc(Strings.create(header.getKey()), Strings.create(header.getValue()));
		}
		return out;
	}

	private static Map<String, String> headers(AMap<AString, ACell> head) {
		ACell given = head.get(Fields.HEADERS);
		if (given == null) return Map.of();
		AMap<AString, ACell> headers = RT.ensureMap(given);
		if (headers == null) throw new InvalidInputException(MALFORMED);
		Map<String, String> out = new LinkedHashMap<>();
		for (long i = 0; i < headers.count(); i++) {
			MapEntry<AString, ACell> header = headers.entryAt(i);
			if (!(header.getValue() instanceof AString value)) throw new InvalidInputException(MALFORMED);
			out.put(header.getKey().toString(), value.toString());
		}
		return out;
	}

	static String header(Map<String, String> headers, String name) {
		for (var header : headers.entrySet()) {
			if (header.getKey().equalsIgnoreCase(name)) return header.getValue();
		}
		return null;
	}

	// ---- pieces ----

	/** Says whether a request or an answer is still to be sent. */
	interface Going {
		/**
		 * Asked before each piece is written.
		 *
		 * @param last whether the other side may have the whole of it after this piece
		 */
		boolean on(boolean last);
	}

	/**
	 * Sends a request or an answer in pieces, each once the one before is written.
	 *
	 * @param going false stops it, telling the other side to forget what it has
	 * @return completes once it is written or stopped, and fails if the socket ends first
	 */
	static CompletableFuture<Void> send(SocketConnection to, AString id, AMap<AString, ACell> head, String body,
			Going going) {
		return send(to, id, head, body, 0, going);
	}

	private static CompletableFuture<Void> send(SocketConnection to, AString id, AMap<AString, ACell> head, String body, int from,
			Going going) {
		int end = Math.min(body.length(), from + PIECE);
		// Half of a character outside the basic plane is not text
		if (end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))) end--;
		boolean last = end == body.length();
		if (!going.on(last)) {
			return (from == 0) ? CompletableFuture.completedFuture(null)
				: to.send(print(Maps.of(Fields.ID, id, Fields.CANCELLED, CVMBool.TRUE)));
		}
		AMap<AString, ACell> piece = whole(id, head, body.substring(from, end));
		if (last) return to.send(print(piece));
		int next = end;
		return to.send(print(piece.assoc(Fields.MORE, CVMBool.TRUE)))
			.thenCompose(written -> send(to, id, Maps.empty(), body, next, going));
	}

	/** One request or answer as its pieces arrive. */
	static final class Arriving {
		final AMap<AString, ACell> head;
		private final StringBuilder body = new StringBuilder();
		private long bytes;

		/** @param first its first piece */
		Arriving(AMap<AString, ACell> first) {
			this.head = first.dissoc(Fields.BODY);
		}

		/** Adds a piece, and says whether it was the last. */
		boolean add(AMap<AString, ACell> piece) {
			AString text = RelayWire.body(piece);
			bytes += text.count();
			body.append(text);
			return !CVMBool.TRUE.equals(piece.get(Fields.MORE));
		}

		/** The size of the body so far. */
		long bytes() { return bytes; }

		String body() { return body.toString(); }
	}

	/** Requests arriving on one link, whole once their last piece is here. */
	static final class Requests {
		private final Map<AString, Arriving> arriving = new HashMap<>();
		private final RelaySettings settings;

		Requests(RelaySettings settings) { this.settings = settings; }

		/**
		 * The request whose last piece this is, or null when there are more to
		 * come or it was cancelled. One larger than the limit arrives without its
		 * body, as its size says.
		 */
		Arriving add(AString id, AMap<AString, ACell> piece) {
			if (CVMBool.TRUE.equals(piece.get(Fields.CANCELLED))) {
				arriving.remove(id);
				return null;
			}
			Arriving request = arriving.computeIfAbsent(id, first -> new Arriving(piece));
			boolean whole = request.add(piece);
			if (request.bytes() > settings.maxRequest()) request.body.setLength(0);
			if (!whole) {
				if (arriving.size() > MAX_ARRIVING * settings.maxCalls()) throw new InvalidInputException(MALFORMED);
				return null;
			}
			arriving.remove(id);
			return request;
		}
	}
}
