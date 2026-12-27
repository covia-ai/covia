package covia.venue.server;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import covia.venue.TrustedProxies;
import covia.venue.relay.RelayAnswer;
import covia.venue.relay.RelayRequest;
import covia.venue.relay.RelaySettings;
import io.javalin.http.Context;

/**
 * Requests that came to this venue through a relay (RELAY.md). Each is sent to
 * the venue's own endpoint over loopback, so it meets the same sign-in, limits
 * and handlers as any other, and carries a mark only this process can make, so
 * that it is never taken for a program on this machine.
 */
public final class RelayedRequests {

	public static final String NO_STREAM = "A relayed MCP endpoint offers no stream to listen to";
	public static final String NO_ANSWER = "The venue's MCP endpoint could not be reached";
	public static final String BAD_HEADER = "A header of the request cannot be passed on";
	public static final String TOO_SLOW = "The venue's MCP endpoint did not answer in time";

	/** The address relayed requests are counted against, in place of this machine's. */
	static final String ADDRESS = "relay";

	/** How long past its caller's wait a request is given up on: the venue ends each in time, unless it is stuck. */
	private static final long BEYOND_MILLIS = 30_000;

	private static final String MARK = "Covia-Relayed";
	private static final String SECRET = secret();
	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
		.proxy(HttpClient.Builder.NO_PROXY).build();

	/** What a caller's request and the venue's answer carry across; anything else is about the hop it came by. */
	private static final List<String> REQUEST_HEADERS = List.of("Authorization", "Content-Type", "Mcp-Session-Id", "MCP-Protocol-Version");
	private static final List<String> ANSWER_HEADERS = List.of("Content-Type", "Mcp-Session-Id", "WWW-Authenticate", "Retry-After");

	private RelayedRequests() {}

	private static String secret() {
		byte[] bytes = new byte[32];
		new SecureRandom().nextBytes(bytes);
		return HexFormat.of().formatHex(bytes);
	}

	/** Whether a request came through a relay, and so from anywhere, though its connection is from this machine. */
	public static boolean isRelayed(Context ctx) { return waitMillis(ctx) != null; }

	/** How long the caller of a relayed request waits for its answer; null for a request that is not relayed. */
	public static Long waitMillis(Context ctx) {
		String mark = (ctx == null) ? null : ctx.header(MARK);
		if (mark == null) return null;
		int split = mark.indexOf(' ');
		if (split < 0 || !MessageDigest.isEqual(mark.substring(0, split).getBytes(StandardCharsets.UTF_8),
				SECRET.getBytes(StandardCharsets.UTF_8))) return null;
		return Long.valueOf(mark.substring(split + 1));
	}

	/** The client address a request counts against. */
	static String clientAddress(Context ctx, TrustedProxies proxies) {
		return isRelayed(ctx) ? ADDRESS : proxies.clientIp(ctx.ip(), ctx.header("X-Forwarded-For"));
	}

	/**
	 * Answers relayed MCP requests from an MCP endpoint of this process.
	 *
	 * @param endpoint its address, asked for each request
	 */
	static Function<RelayRequest, RelayAnswer> mcp(Supplier<URI> endpoint, RelaySettings settings) {
		// Told to the venue, which answers a call that takes longer with the job to collect, while its caller still waits
		long wait = Math.max(1, settings.callMillis() / 4 * 3);
		return request -> {
			boolean post = "POST".equalsIgnoreCase(request.method());
			if (!post && !"DELETE".equalsIgnoreCase(request.method())) return RelayAnswer.error(405, NO_STREAM);
			HttpRequest.Builder local = HttpRequest.newBuilder(endpoint.get())
				.timeout(Duration.ofMillis(settings.callMillis() + BEYOND_MILLIS))
				.method(post ? "POST" : "DELETE", HttpRequest.BodyPublishers.ofString(request.body()))
				.header(MARK, SECRET + " " + wait)
				// An answer crosses a relay whole, so a stream of progress would reach nobody
				.header("Accept", "application/json");
			try {
				for (String name : REQUEST_HEADERS) {
					String value = request.header(name);
					if (value != null) local.header(name, value);
				}
				HttpResponse<String> answer = HTTP.send(local.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
				Map<String, String> headers = new LinkedHashMap<>();
				for (String name : ANSWER_HEADERS) answer.headers().firstValue(name).ifPresent(value -> headers.put(name, value));
				return new RelayAnswer(answer.statusCode(), headers, answer.body());
			} catch (IllegalArgumentException e) { // a header that HTTP cannot carry
				return RelayAnswer.error(400, BAD_HEADER);
			} catch (HttpTimeoutException e) {
				return RelayAnswer.error(504, TOO_SLOW);
			} catch (IOException e) {
				return RelayAnswer.error(503, NO_ANSWER);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return RelayAnswer.error(503, NO_ANSWER);
			}
		};
	}
}
