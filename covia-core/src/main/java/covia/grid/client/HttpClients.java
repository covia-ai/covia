package covia.grid.client;

import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.PushPromiseHandler;
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

import convex.core.util.ThreadUtils;
import covia.exception.ResponseException;

/**
 * HTTP clients whose {@link HttpClient#sendAsync} does not depend on Java's
 * shared thread pool ({@code ForkJoinPool.commonPool()}).
 *
 * <p>The JDK's own client completes every {@code sendAsync} on that pool,
 * whatever executor it is given. While other code in the process keeps the
 * pool busy, an answer that has arrived is not seen, and neither is the
 * request's own timeout. {@link HttpClient#send} uses no such pool, so these
 * clients run it on a virtual thread for each request. What depends on the
 * answer runs there too, and may block.</p>
 *
 * <p>Everything else is the JDK's, with these exceptions:</p>
 * <ul>
 * <li>Closing a client does not wait for a request handed to {@code sendAsync}
 * that has yet to start.</li>
 * <li>Cancelling ends an answer whose body is still arriving only when that body
 * can be closed, as those of {@code BodyHandlers.ofInputStream()} and
 * {@code ofLines()} can.</li>
 * <li>A body subscriber's own subclass of {@link IOException} arrives as the
 * cause of a plain one.</li>
 * <li>Opening a WebSocket still depends on the shared pool, since the JDK offers
 * no blocking way to do it.</li>
 * </ul>
 */
public final class HttpClients {

	/** An answer larger than its reader takes; the size is the limit, in bytes. */
	public static final String TOO_LARGE = "The response is larger than the %d bytes accepted";
	/** An answer that has not arrived whole in the time allowed for it. */
	public static final String TOO_SLOW = "The response did not arrive whole within %s";

	private static final Executor THREADS = ThreadUtils.getVirtualExecutor();

	private HttpClients() { }

	/** As {@link HttpClient#newBuilder()}, for a client that does not depend on the shared pool. */
	public static HttpClient.Builder newBuilder() {
		return new Builder(HttpClient.newBuilder());
	}

	/**
	 * As {@link HttpClient#sendAsync(HttpRequest, BodyHandler)}, with a limit on
	 * the whole exchange. {@link HttpRequest#timeout()} covers only what comes
	 * before the body, so a server that stalls or trickles its body holds a
	 * request that has no other limit for ever. An exchange over its limit is
	 * ended and fails with an {@link HttpTimeoutException}.
	 */
	public static <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpClient client, HttpRequest request,
			BodyHandler<T> handler, Duration limit) {
		CompletableFuture<HttpResponse<T>> answer = client.sendAsync(request, handler);
		CompletableFuture<HttpResponse<T>> result = answer.copy();
		THREADS.execute(() -> {
			try {
				answer.get(limit.toNanos(), TimeUnit.NANOSECONDS);
			} catch (TimeoutException e) {
				result.completeExceptionally(new HttpTimeoutException(TOO_SLOW.formatted(limit)));
				answer.cancel(true);
			} catch (Exception e) {
				// The result has it too
			}
		});
		return result;
	}

	/**
	 * Reads a body as {@code handler} does, but at most {@code max} bytes of it.
	 * A longer one is abandoned there, and the request fails with a
	 * {@link ResponseException} ({@link #TOO_LARGE}); from
	 * {@link HttpClient#send} that is the cause of an {@link IOException}.
	 */
	public static <T> BodyHandler<T> limited(BodyHandler<T> handler, long max) {
		return info -> new Limited<>(handler.apply(info), max);
	}

	private static final class Limited<T> implements BodySubscriber<T> {
		private final BodySubscriber<T> subscriber;
		private final long max;
		private Flow.Subscription subscription;
		private long read;

		Limited(BodySubscriber<T> subscriber, long max) {
			this.subscriber = subscriber;
			this.max = max;
		}

		@Override public CompletionStage<T> getBody() { return subscriber.getBody(); }
		@Override public void onSubscribe(Flow.Subscription subscription) {
			this.subscription = subscription;
			subscriber.onSubscribe(subscription);
		}
		@Override public void onNext(List<ByteBuffer> item) {
			if (read > max) return;
			for (ByteBuffer buffer : item) read += buffer.remaining();
			if (read <= max) {
				subscriber.onNext(item);
			} else {
				subscription.cancel();
				subscriber.onError(new ResponseException(TOO_LARGE.formatted(max)));
			}
		}
		@Override public void onError(Throwable e) { if (read <= max) subscriber.onError(e); }
		@Override public void onComplete() { if (read <= max) subscriber.onComplete(); }
	}

	/** One request. Cancelling it interrupts its thread while that is sending it, and closes a body still open after. */
	private static final class Exchange {
		private Thread sender;
		private CompletionStage<?> body;
		private boolean cancelled;

		/** Whether it may be sent, by this thread. */
		synchronized boolean begin() {
			if (!cancelled) sender = Thread.currentThread();
			return !cancelled;
		}

		/** Leaves this thread to what depends on the answer, clear of a late interrupt. */
		synchronized void end() {
			sender = null;
			Thread.interrupted();
		}

		/** Takes note of the answer's body as soon as it has one: an interrupted {@code send} may lose it. */
		<T> CompletionStage<T> body(CompletionStage<T> body) {
			boolean unwanted;
			synchronized (this) {
				this.body = body;
				unwanted = cancelled;
			}
			if (unwanted) close(body);
			return body;
		}

		void cancel() {
			CompletionStage<?> open;
			synchronized (this) {
				cancelled = true;
				if (sender != null) sender.interrupt();
				open = body;
			}
			if (open != null) close(open);
		}

		private static void close(CompletionStage<?> body) {
			body.thenAccept(open -> {
				if (open instanceof AutoCloseable closeable) try {
					closeable.close();
				} catch (Exception e) {
					// Nobody wants the answer any more
				}
			});
		}
	}

	/** Reads an answer's body as {@code subscriber} does, telling the exchange of it. */
	private record Body<T>(BodySubscriber<T> subscriber, Exchange exchange) implements BodySubscriber<T> {
		@Override public CompletionStage<T> getBody() { return exchange.body(subscriber.getBody()); }
		@Override public void onSubscribe(Flow.Subscription subscription) { subscriber.onSubscribe(subscription); }
		@Override public void onNext(List<ByteBuffer> item) { subscriber.onNext(item); }
		@Override public void onError(Throwable e) { subscriber.onError(e); }
		@Override public void onComplete() { subscriber.onComplete(); }
	}

	/** The answer to a request, or what is made of it. As with the JDK's, cancelling any of them ends the request. */
	private static final class Answer<T> extends CompletableFuture<T> {
		private final Exchange exchange;

		Answer(Exchange exchange) { this.exchange = exchange; }

		@Override public <U> CompletableFuture<U> newIncompleteFuture() { return new Answer<>(exchange); }
		@Override public Executor defaultExecutor() { return THREADS; }
		@Override public boolean cancel(boolean mayInterruptIfRunning) {
			boolean ended = isDone();
			boolean cancelled = super.cancel(mayInterruptIfRunning);
			if (!ended && mayInterruptIfRunning) exchange.cancel();
			return cancelled;
		}
	}

	private static final class Client extends HttpClient {
		private final HttpClient client;

		Client(HttpClient client) { this.client = client; }

		@Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, BodyHandler<T> handler) {
			Exchange exchange = new Exchange();
			Answer<HttpResponse<T>> answer = new Answer<>(exchange);
			THREADS.execute(() -> {
				if (!exchange.begin()) {
					answer.completeExceptionally(new CancellationException());
					return;
				}
				HttpResponse<T> response = null;
				Throwable failure = null;
				try {
					response = client.send(request, info -> new Body<>(handler.apply(info), exchange));
				} catch (InterruptedException e) {
					failure = new CancellationException();
				} catch (Throwable e) {
					failure = original(e);
				}
				exchange.end();
				if (failure != null) answer.completeExceptionally(failure);
				else answer.complete(response);
			});
			return answer;
		}

		/** What {@code sendAsync} would fail with: {@code send} wraps what is no {@link IOException} in one. */
		private static Throwable original(Throwable e) {
			Throwable cause = e.getCause();
			return (e.getClass() == IOException.class && cause != null && !(cause instanceof IOException)) ? cause : e;
		}

		/** A server's pushes need the JDK's own {@code sendAsync}, and so the shared pool. */
		@Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, BodyHandler<T> handler,
				PushPromiseHandler<T> pushes) {
			return (pushes == null) ? sendAsync(request, handler) : client.sendAsync(request, handler, pushes);
		}

		@Override public <T> HttpResponse<T> send(HttpRequest request, BodyHandler<T> handler) throws IOException, InterruptedException {
			return client.send(request, handler);
		}

		@Override public Optional<CookieHandler> cookieHandler() { return client.cookieHandler(); }
		@Override public Optional<Duration> connectTimeout() { return client.connectTimeout(); }
		@Override public Redirect followRedirects() { return client.followRedirects(); }
		@Override public Optional<ProxySelector> proxy() { return client.proxy(); }
		@Override public SSLContext sslContext() { return client.sslContext(); }
		@Override public SSLParameters sslParameters() { return client.sslParameters(); }
		@Override public Optional<Authenticator> authenticator() { return client.authenticator(); }
		@Override public Version version() { return client.version(); }
		@Override public Optional<Executor> executor() { return client.executor(); }
		@Override public WebSocket.Builder newWebSocketBuilder() { return client.newWebSocketBuilder(); }
		@Override public void shutdown() { client.shutdown(); }
		@Override public boolean awaitTermination(Duration duration) throws InterruptedException { return client.awaitTermination(duration); }
		@Override public boolean isTerminated() { return client.isTerminated(); }
		@Override public void shutdownNow() { client.shutdownNow(); }
		@Override public void close() { client.close(); }
	}

	private static final class Builder implements HttpClient.Builder {
		private final HttpClient.Builder builder;

		Builder(HttpClient.Builder builder) { this.builder = builder; }

		@Override public HttpClient.Builder cookieHandler(CookieHandler handler) { builder.cookieHandler(handler); return this; }
		@Override public HttpClient.Builder connectTimeout(Duration duration) { builder.connectTimeout(duration); return this; }
		@Override public HttpClient.Builder sslContext(SSLContext context) { builder.sslContext(context); return this; }
		@Override public HttpClient.Builder sslParameters(SSLParameters parameters) { builder.sslParameters(parameters); return this; }
		@Override public HttpClient.Builder executor(Executor executor) { builder.executor(executor); return this; }
		@Override public HttpClient.Builder followRedirects(HttpClient.Redirect policy) { builder.followRedirects(policy); return this; }
		@Override public HttpClient.Builder version(HttpClient.Version version) { builder.version(version); return this; }
		@Override public HttpClient.Builder priority(int priority) { builder.priority(priority); return this; }
		@Override public HttpClient.Builder proxy(ProxySelector selector) { builder.proxy(selector); return this; }
		@Override public HttpClient.Builder authenticator(Authenticator authenticator) { builder.authenticator(authenticator); return this; }
		@Override public HttpClient.Builder localAddress(InetAddress address) { builder.localAddress(address); return this; }
		@Override public HttpClient build() { return new Client(builder.build()); }
	}
}
