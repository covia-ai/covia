package covia.adapter.messaging;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import convex.core.data.ACell;
import convex.core.util.JSON;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.grid.client.HttpClients;

/** Bounded JSON transport. Sends are never automatically retried after uncertain delivery. */
public final class MessagingHttp {
	public static final String INVALID_URL = "apiUrl must be HTTPS (HTTP is allowed only on loopback), without credentials, query or fragment";
	public static final String INVALID_SOCKET_URL = "Provider socket URL must be WSS (WS is allowed only on loopback), without credentials or fragment";
	public static final String INVALID_DOWNLOAD_URL = "Provider download URL must be HTTPS (HTTP is allowed only on loopback), without credentials or fragment";
	public static final String UNAVAILABLE = "Messaging credential is unavailable";
	public static final String HTTP_ERROR = "Messaging provider returned HTTP %d";
	public static final String RESPONSE_ERROR = "Messaging provider returned an invalid or oversized response";
	public static final String IO_ERROR = "Messaging request failed; delivery may be uncertain";
	private static final HttpClient CLIENT = HttpClients.newBuilder().connectTimeout(Duration.ofSeconds(10))
		.followRedirects(HttpClient.Redirect.NEVER).build();
	private static final int MAX_RESPONSE = 1024 * 1024;
	private MessagingHttp() { }
	public static String endpoint(String value) {
		try {
			URI uri = URI.create(value);
			String host = uri.getHost();
			if (host == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
				|| !("https".equals(uri.getScheme()) || (loopback(host) && "http".equals(uri.getScheme())))) throw new IllegalArgumentException();
			return value.replaceAll("/+$", "");
		} catch (IllegalArgumentException e) { throw new IllegalArgumentException(INVALID_URL); }
	}
	/**
	 * A provider-issued event socket URL. Its query may carry a single-use connection ticket.
	 *
	 * @throws ResponseException when the provider issued an unusable URL
	 */
	public static URI socket(String value) {
		try {
			URI uri = URI.create(value);
			String host = uri.getHost();
			if (host == null || uri.getUserInfo() != null || uri.getFragment() != null
				|| !("wss".equals(uri.getScheme()) || (loopback(host) && "ws".equals(uri.getScheme())))) throw new IllegalArgumentException();
			return uri;
		} catch (IllegalArgumentException | NullPointerException e) { throw new ResponseException(INVALID_SOCKET_URL); }
	}
	private static boolean loopback(String host) {
		return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
	}
	/**
	 * A provider-issued download URL, such as a short-lived media link. Unlike
	 * {@link #endpoint} its query is kept, since it may carry the link's signature.
	 *
	 * @throws ResponseException when the provider issued an unusable URL
	 */
	public static URI download(String value) {
		try {
			URI uri = URI.create(value);
			String host = uri.getHost();
			if (host == null || uri.getUserInfo() != null || uri.getFragment() != null
				|| !("https".equals(uri.getScheme()) || (loopback(host) && "http".equals(uri.getScheme())))) throw new IllegalArgumentException();
			return uri;
		} catch (IllegalArgumentException | NullPointerException e) { throw new ResponseException(INVALID_DOWNLOAD_URL); }
	}
	public static ACell post(String url, String token, ACell body) {
		return post(url, token, body, Duration.ofSeconds(30));
	}
	static ACell post(String url, String token, ACell body, Duration timeout) {
		HttpRequest request = authorised(url, token, timeout).header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(JSON.print(body).toString(), StandardCharsets.UTF_8)).build();
		return json(exchange(request, timeout, MAX_RESPONSE, IO_ERROR));
	}
	/** A bounded JSON GET with the provider's bearer token. */
	public static ACell get(String url, String token) {
		Duration timeout = Duration.ofSeconds(30);
		return json(exchange(authorised(url, token, timeout).GET().build(), timeout, MAX_RESPONSE, IO_ERROR));
	}
	/** Bytes from a provider download URL with the provider's bearer token, at most {@code max} of them. */
	public static MessagingMedia.Fetched fetch(URI url, String token, int max) {
		Duration timeout = Duration.ofSeconds(60);
		HttpResponse<byte[]> response = exchange(authorised(url.toString(), token, timeout).GET().build(), timeout, max,
			MessagingMedia.TOO_LARGE);
		return new MessagingMedia.Fetched(response.body(), response.headers().firstValue("Content-Type").orElse(null));
	}
	private static HttpRequest.Builder authorised(String url, String token, Duration timeout) {
		if (token == null || token.isBlank() || token.contains("\r") || token.contains("\n")) throw new UnavailableException(UNAVAILABLE);
		return HttpRequest.newBuilder(URI.create(url)).timeout(timeout).header("Authorization", "Bearer " + token);
	}
	private static ACell json(HttpResponse<byte[]> response) {
		try { return MessagingSettings.object(JSON.parse(new String(response.body(), StandardCharsets.UTF_8))); }
		catch (RuntimeException e) { throw new ResponseException(RESPONSE_ERROR); }
	}
	/**
	 * Failures carry no cause, so a provider's response body never leaks through them.
	 *
	 * @param oversize the failure for a body over {@code max}: a send's receipt stays uncertain, a download is too large
	 * @throws ResponseException when the provider answers with an error status or an oversized body
	 * @throws UnavailableException when the provider cannot be reached in time
	 */
	private static HttpResponse<byte[]> exchange(HttpRequest request, Duration timeout, int max, String oversize) {
		try {
			// HttpRequest.timeout does not bound a stalled response body. Bound the
			// complete exchange and cancel unfinished I/O on timeout or interruption.
			var pending = CLIENT.sendAsync(request, info -> new LimitedBodySubscriber(max));
			HttpResponse<byte[]> response;
			try { response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS); }
			finally { if (!pending.isDone()) pending.cancel(true); }
			if (response.statusCode() < 200 || response.statusCode() >= 300) throw new ResponseException(HTTP_ERROR.formatted(response.statusCode()));
			return response;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt(); throw new UnavailableException(IO_ERROR);
		} catch (ExecutionException e) {
			// The subscriber's refusal is the cause, or (JDK 27 on) wrapped in an IOException beneath it.
			for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
				if (t instanceof IllegalStateException s && RESPONSE_ERROR.equals(s.getMessage())) throw new ResponseException(oversize);
			}
			throw new UnavailableException(IO_ERROR);
		} catch (TimeoutException e) { throw new UnavailableException(IO_ERROR); }
	}
	private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
		private final java.util.concurrent.CompletableFuture<byte[]> result = new java.util.concurrent.CompletableFuture<>();
		private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
		private final int max;
		private java.util.concurrent.Flow.Subscription subscription;
		LimitedBodySubscriber(int max) { this.max = max; }
		@Override public java.util.concurrent.CompletionStage<byte[]> getBody() { return result; }
		@Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { subscription = s; s.request(1); }
		@Override public void onNext(java.util.List<java.nio.ByteBuffer> buffers) {
			for (var buffer : buffers) {
				if (buffer.remaining() > max - bytes.size()) {
					subscription.cancel(); result.completeExceptionally(new IllegalStateException(RESPONSE_ERROR)); return;
				}
				byte[] chunk = new byte[buffer.remaining()]; buffer.get(chunk); bytes.writeBytes(chunk);
			}
			subscription.request(1);
		}
		@Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
		@Override public void onComplete() { result.complete(bytes.toByteArray()); }
	}
}
