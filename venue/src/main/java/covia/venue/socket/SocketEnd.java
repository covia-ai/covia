package covia.venue.socket;

import java.util.Objects;

/**
 * Why a WebSocket ended, or never opened.
 *
 * @param kind what ended it
 * @param code the HTTP status for {@link Kind#REFUSED}, the WebSocket close code for {@link Kind#CLOSED}, else null
 * @param reason what happened, for a person to read; for {@link Kind#CLOSED} in the other side's words when it gave any
 */
public record SocketEnd(Kind kind, Integer code, String reason) {

	/** The code of a side that closes it because it has finished. */
	public static final int NORMAL = 1000;

	public enum Kind {
		/** The server answered the opening request with an HTTP status instead of opening it. */
		REFUSED,
		/** The other side closed it. */
		CLOSED,
		/** This side closed it. */
		CLOSED_HERE,
		/** Nothing was heard from the other side for two ping intervals. */
		SILENT,
		/** The other side sent a message longer than the limit. */
		OVERSIZED,
		/** Anything else: it could not connect, the connection broke, or handling a message failed. */
		FAILED
	}

	public SocketEnd {
		Objects.requireNonNull(kind, "kind");
		Objects.requireNonNull(reason, "reason");
	}
}
