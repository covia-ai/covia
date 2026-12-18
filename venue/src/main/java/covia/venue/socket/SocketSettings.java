package covia.venue.socket;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Objects;

import covia.venue.VenueClock;

/**
 * How a WebSocket is kept.
 *
 * @param clock what times pings and reconnecting
 * @param http the client that opens it
 * @param pingMillis how often to ping; a socket silent through two pings ends when the next is due
 * @param maxMessage the longest message accepted, in characters
 * @param maxQueued the most characters that may wait to be sent; one message may always wait
 * @param firstRetryMillis the longest first wait before {@link SocketClient} reconnects after a failure
 * @param maxRetryMillis the longest wait that doubling it may reach
 */
public record SocketSettings(VenueClock clock, HttpClient http, long pingMillis, int maxMessage, long maxQueued,
		long firstRetryMillis, long maxRetryMillis) {

	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

	/** The system clock, a ping every 30 seconds, messages and a queue up to 1 MiB, and retries from 1 second up to 1 minute. */
	public static final SocketSettings DEFAULT = new SocketSettings(VenueClock.SYSTEM, HTTP, 30_000, 1 << 20, 1 << 20, 1_000, 60_000);

	public SocketSettings {
		Objects.requireNonNull(clock, "clock");
		Objects.requireNonNull(http, "http");
		if (pingMillis <= 0 || maxMessage <= 0 || maxQueued < 0 || firstRetryMillis <= 0 || maxRetryMillis < firstRetryMillis) {
			throw new IllegalArgumentException("Intervals and limits must be positive, and the longest retry at least the first");
		}
	}

	public SocketSettings withClock(VenueClock clock) {
		return new SocketSettings(clock, http, pingMillis, maxMessage, maxQueued, firstRetryMillis, maxRetryMillis);
	}

	public SocketSettings withHttp(HttpClient http) {
		return new SocketSettings(clock, http, pingMillis, maxMessage, maxQueued, firstRetryMillis, maxRetryMillis);
	}

	public SocketSettings withPing(long pingMillis) {
		return new SocketSettings(clock, http, pingMillis, maxMessage, maxQueued, firstRetryMillis, maxRetryMillis);
	}

	public SocketSettings withLimits(int maxMessage, long maxQueued) {
		return new SocketSettings(clock, http, pingMillis, maxMessage, maxQueued, firstRetryMillis, maxRetryMillis);
	}

	public SocketSettings withRetry(long firstRetryMillis, long maxRetryMillis) {
		return new SocketSettings(clock, http, pingMillis, maxMessage, maxQueued, firstRetryMillis, maxRetryMillis);
	}
}
