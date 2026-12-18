package covia.venue.relay;

import java.util.Objects;

import covia.venue.socket.SocketSettings;

/**
 * A relay's limits and waits, for either side. Sizes are in bytes of UTF-8
 * text, and waits in milliseconds.
 *
 * @param socket how WebSockets are kept, with the clock and HTTP client the relay uses
 * @param maxRequest the largest request body carried
 * @param maxAnswer the largest answer body carried
 * @param maxPost the largest HTTP body one poll or answer may have: an answer grows when it is written as JSON
 * @param maxCalls the most calls a private venue may have in progress
 * @param maxHeld the most the public side may hold at once for all the calls it carries
 * @param callMillis the longest a call may take
 * @param reconnectMillis how long a private venue that went away without saying so is waited for
 * @param pollMillis how long a poll waits for a call
 * @param maxAgeMillis how old a WebSocket may grow before it is opened afresh, which proves its credential again
 * @param checkMillis how often the public side asks again whether an open WebSocket's venue may still have it
 * @param againMillis how long the private side waits before it tries a WebSocket again while it polls, or the
 *        relay again after another process took its venue's place
 */
public record RelaySettings(SocketSettings socket, int maxRequest, int maxAnswer, int maxPost, int maxCalls, long maxHeld,
		long callMillis, long reconnectMillis, long pollMillis, long maxAgeMillis, long checkMillis, long againMillis) {

	private static final int MIB = 1 << 20;
	private static final long SECOND = 1_000, MINUTE = 60 * SECOND, DAY = 24 * 60 * MINUTE;

	/**
	 * Requests of 1 MiB and answers of 4 MiB, 8 calls in progress of up to a
	 * minute each, 256 MiB held in all, 10 seconds to reconnect, polls of 20
	 * seconds, and a fresh WebSocket daily.
	 */
	public static final RelaySettings DEFAULT = new RelaySettings(SocketSettings.DEFAULT, MIB, 4 * MIB, 9 * MIB, 8, 256L * MIB,
		MINUTE, 10 * SECOND, 20 * SECOND, DAY, 5 * MINUTE, 10 * MINUTE);

	public RelaySettings {
		Objects.requireNonNull(socket, "socket");
		if (maxRequest <= 0 || maxAnswer <= 0 || maxPost <= 0 || maxCalls <= 0 || maxHeld <= 0 || callMillis <= 0 || reconnectMillis <= 0
			|| pollMillis <= 0 || maxAgeMillis <= 0 || checkMillis <= 0 || againMillis <= 0) {
			throw new IllegalArgumentException("A relay's limits and waits must be positive");
		}
	}

	public RelaySettings withSocket(SocketSettings socket) {
		return new RelaySettings(socket, maxRequest, maxAnswer, maxPost, maxCalls, maxHeld, callMillis, reconnectMillis, pollMillis,
			maxAgeMillis, checkMillis, againMillis);
	}

	public RelaySettings withSizes(int maxRequest, int maxAnswer, int maxPost) {
		return new RelaySettings(socket, maxRequest, maxAnswer, maxPost, maxCalls, maxHeld, callMillis, reconnectMillis, pollMillis,
			maxAgeMillis, checkMillis, againMillis);
	}

	public RelaySettings withCalls(int maxCalls, long maxHeld, long callMillis) {
		return new RelaySettings(socket, maxRequest, maxAnswer, maxPost, maxCalls, maxHeld, callMillis, reconnectMillis, pollMillis,
			maxAgeMillis, checkMillis, againMillis);
	}

	public RelaySettings withWaits(long reconnectMillis, long pollMillis, long againMillis) {
		return new RelaySettings(socket, maxRequest, maxAnswer, maxPost, maxCalls, maxHeld, callMillis, reconnectMillis, pollMillis,
			maxAgeMillis, checkMillis, againMillis);
	}

	public RelaySettings withChecks(long maxAgeMillis, long checkMillis) {
		return new RelaySettings(socket, maxRequest, maxAnswer, maxPost, maxCalls, maxHeld, callMillis, reconnectMillis, pollMillis,
			maxAgeMillis, checkMillis, againMillis);
	}

	/** The socket settings for a side that may have this many messages waiting to be sent, one for each call at most. */
	SocketSettings socketFor(int calls) {
		return socket.withLimits(Math.max(socket.maxMessage(), RelayWire.MAX_MESSAGE),
			Math.max(socket.maxQueued(), (calls + 1L) * RelayWire.MAX_MESSAGE));
	}
}
