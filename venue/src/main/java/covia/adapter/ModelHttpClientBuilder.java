package covia.adapter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.CookieHandler;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

import covia.exception.ConfigurationException;
import covia.exception.CoviaException;
import covia.grid.client.HttpClients;
import covia.grid.client.RetryPolicy;
import covia.venue.Engine;
import covia.venue.RequestContext;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;

/** LangChain's transport extension: authorise the actual provider request,
 * using the context of this invocation, including harness calls, and keep the
 * {@code Retry-After} its answer carries, which langchain4j's failure drops.
 * The upstream default JDK transport never follows redirects.
 *
 * <p>A streamed request runs on the JDK transport's publisher, whatever API the
 * provider's model uses: its subscription closes the connection at any point,
 * before the response has begun too, and it reports the end of the stream. The
 * {@link ModelStream} of the call sees every byte that arrives. A model
 * call has no read timeout: how long to wait is the caller's to say (MODELS.md
 * §5.3). Any other request asks for one with {@link #withReadTimeout()}.</p>
 *
 * <p>Everything built here shares one JDK client, whose thread and connections
 * end when this is closed, after the call.</p>
 *
 * <p>A request the JDK refuses to build, almost always because the API key
 * holds a character a header can't (a newline, a byte-order mark), fails
 * once with {@link #UNSENDABLE_REQUEST} and nothing of the original
 * exception: the JDK's message quotes the whole {@code Authorization} header,
 * key included, and langchain4j and the venue would log it (security#65).</p> */
final class ModelHttpClientBuilder implements HttpClientBuilder, AutoCloseable {

	static final String UNSENDABLE_REQUEST =
		"The request to the model provider could not be built: a header, such as the API key, or the URL holds characters HTTP doesn't allow; check the apiKey input or the secret it comes from";

	/** Refuses a request that may not be sent, by throwing. */
	private final Consumer<HttpRequest> guard;
	/** The call the next request belongs to. */
	private volatile ModelStream call = new ModelStream();
	private BodyEditor editor = null;
	private boolean timesReads = false;
	private final Answers answers = new Answers();
	private final JdkHttpClientBuilder delegate = new JdkHttpClientBuilder()
		.httpClientBuilder(HttpClients.newBuilder().cookieHandler(answers));
	private JdkHttpClient transport = null;

	/**
	 * @param configured the provider URL when the operator configured it, such
	 *        as the venue's Ollama URL, whose requests pass the address policy
	 *        ({@link Engine#requireOutboundHttp(RequestContext, String, String, String)});
	 *        null when a caller named it or it is a hosted provider's own
	 */
	ModelHttpClientBuilder(Engine engine, RequestContext ctx, String configured) {
		this(request -> engine.requireOutboundHttp(ctx, request.method().name(), request.url(), configured));
	}

	ModelHttpClientBuilder(Consumer<HttpRequest> guard) {
		this.guard = guard;
	}

	/**
	 * The headers of the provider's answers: the JDK client shows every response's to its
	 * cookie handler. This one keeps no cookies.
	 *
	 * <p>It refers to nothing else. The JDK client's own thread holds it, and ends by itself
	 * only once nobody holds the client, so a handler that led back to the client would keep
	 * both for good.</p>
	 */
	private static final class Answers extends CookieHandler {
		volatile Long retryAfter;

		@Override public Map<String, List<String>> get(URI uri, Map<String, List<String>> requestHeaders) {
			return Map.of();
		}
		@Override public void put(URI uri, Map<String, List<String>> headers) {
			String value = java.net.http.HttpHeaders.of(headers, (name, v) -> true).firstValue("Retry-After").orElse(null);
			long wait = RetryPolicy.parseRetryAfterMs(value, System.currentTimeMillis());
			retryAfter = (wait == 0) ? null : Math.ceilDiv(wait, 1000L);
		}
	}

	/** Changes the bodies of a provider's requests and responses, where langchain4j's form of them isn't the provider's. */
	interface BodyEditor {
		/** The request's body as the provider takes it. */
		String request(String body);
		/** A response's body, or the data of one event of a stream, as langchain4j reads it. */
		String response(String body);
	}

	/** Passes every body through {@code editor}. */
	ModelHttpClientBuilder editing(BodyEditor editor) {
		this.editor = editor;
		return this;
	}

	/** Obeys the read timeout langchain4j sets, for a request that is no model call. */
	ModelHttpClientBuilder withReadTimeout() {
		timesReads = true;
		return this;
	}

	/** Starts a call, one at a time: the stream its requests are answered on. */
	ModelStream newCall() {
		ModelStream stream = new ModelStream();
		call = stream;
		return stream;
	}

	/** The seconds the last answer asked its caller to wait before another request, or null when it didn't say. */
	Long retryAfter() {
		return answers.retryAfter;
	}

	@Override public Duration connectTimeout() { return delegate.connectTimeout(); }
	@Override public Duration readTimeout() { return delegate.readTimeout(); }
	@Override public HttpClientBuilder connectTimeout(Duration timeout) { delegate.connectTimeout(timeout); return this; }
	@Override public HttpClientBuilder readTimeout(Duration timeout) {
		if (timesReads) delegate.readTimeout(timeout);
		return this;
	}

	/** Closes the client once nothing is being sent or received on it. Interrupting the caller ends what still is. */
	@Override public void close() {
		if (transport == null) return;
		try {
			transport.close();
		} catch (IOException e) {
			// Only the JDK client's own close can fail, and it doesn't
			throw new UncheckedIOException(e);
		}
	}

	/** The timeouts are those set when this is first called. */
	@Override public HttpClient build() {
		if (transport == null) transport = delegate.build();
		HttpClient client = transport;
		return new HttpClient() {
			private void require(HttpRequest request) {
				try {
					guard.accept(request);
				} catch (CoviaException refused) {
					// The refusal is final: LangChainAdapter.providerFailure reports it itself.
					throw new NonRetriableException(refused);
				}
			}
			@Override public SuccessfulHttpResponse execute(HttpRequest request) {
				// The provider answered the streamed request whole: this is that answer
				SuccessfulHttpResponse whole = call.whole();
				if (whole != null) return edited(whole);
				require(request);
				try {
					return edited(client.execute(edited(request)));
				} catch (IllegalArgumentException e) {
					throw unsendable();
				}
			}
			@Override public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
				try {
					require(request);
					return client.executeAsync(edited(request)).thenApply(ModelHttpClientBuilder.this::edited).exceptionallyCompose(e ->
						CompletableFuture.failedFuture(isUnsendable(e) ? unsendable() : e));
				} catch (IllegalArgumentException e) {
					return CompletableFuture.failedFuture(unsendable());
				} catch (RuntimeException e) {
					return CompletableFuture.failedFuture(e);
				}
			}
			@Override public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
				require(request);
				ModelStream stream = call;
				try {
					client.stream(edited(request), stream.counting(parser))
						.subscribe(relay(listener, stream));
				} catch (IllegalArgumentException e) {
					throw unsendable();
				}
			}
		};
	}

	private HttpRequest edited(HttpRequest request) {
		if (editor == null || request.body() == null) return request;
		return HttpRequest.builder().method(request.method()).url(request.url()).headers(request.headers())
			.body(editor.request(request.body())).build();
	}

	private SuccessfulHttpResponse edited(SuccessfulHttpResponse response) {
		if (editor == null || response.body() == null) return response;
		return SuccessfulHttpResponse.builder().statusCode(response.statusCode()).headers(response.headers())
			.body(editor.response(response.body())).build();
	}

	private ServerSentEvent edited(ServerSentEvent event) {
		if (editor == null || event.data() == null) return event;
		return new ServerSentEvent(event.event(), editor.response(event.data()));
	}

	/** Hands what the transport publishes to the model's listener, and the stream's course to the call. */
	private Flow.Subscriber<HttpStreamingEvent> relay(ServerSentEventListener listener, ModelStream stream) {
		return new Flow.Subscriber<>() {
			@Override public void onSubscribe(Flow.Subscription subscription) {
				stream.opened(subscription);
				subscription.request(Long.MAX_VALUE);
			}
			@Override public void onNext(HttpStreamingEvent event) {
				try {
					deliver(event);
				} catch (RuntimeException e) {
					// The model could not read it, so nothing after it helps
					stream.cancel();
					onError(e);
				}
			}
			private void deliver(HttpStreamingEvent event) {
				if (event instanceof HttpResponseReceived received) {
					stream.answered(received.response());
					listener.onOpen(received.response());
				} else if (event instanceof ServerSentEvent sse) {
					stream.event(sse);
					listener.onEvent(edited(sse), stream.context());
				}
			}
			@Override public void onError(Throwable e) {
				try {
					listener.onError(isUnsendable(e) ? unsendable() : e);
				} finally {
					stream.ended();
				}
			}
			@Override public void onComplete() {
				try {
					if (stream.close()) listener.onClose();
				} finally {
					stream.ended();
				}
			}
		};
	}

	/** The failure for a request the JDK won't build. Final, so never retried,
	 *  and without the original exception, whose message holds the header. */
	static NonRetriableException unsendable() {
		return new NonRetriableException(new ConfigurationException(UNSENDABLE_REQUEST));
	}

	private static boolean isUnsendable(Throwable e) {
		Throwable cause = (e instanceof CompletionException && e.getCause() != null) ? e.getCause() : e;
		return cause instanceof IllegalArgumentException;
	}
}
