package covia.adapter;

import java.net.http.HttpClient.Version;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import covia.exception.ConfigurationException;
import covia.exception.CoviaException;
import covia.venue.Engine;
import covia.venue.RequestContext;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;

/** LangChain's transport extension: authorise the actual provider request on
 * every attempt, using the context of this invocation, including harness calls.
 * The upstream default JDK transport never follows redirects.
 *
 * <p>A request the JDK refuses to build, almost always because the API key
 * holds a character a header can't (a newline, a byte-order mark), fails
 * once with {@link #UNSENDABLE_REQUEST} and nothing of the original
 * exception: the JDK's message quotes the whole {@code Authorization} header,
 * key included, and langchain4j and the venue would log it (security#65).</p> */
final class ModelHttpClientBuilder implements HttpClientBuilder {

	static final String UNSENDABLE_REQUEST =
		"The request to the model provider could not be built: a header, such as the API key, or the URL holds characters HTTP doesn't allow; check the apiKey input or the secret it comes from";

	private record Timeouts(Duration connect, Duration read) {}

	/**
	 * One client for each pair of timeouts, which the code fixes, so there are only
	 * a few. A model is built for every call, and a client of its own would hold a
	 * selector thread until it was collected and connect afresh each time.
	 *
	 * <p>HTTP/1.1, so calls made at once have a connection each: over HTTP/2 they
	 * would share one, and fail past the number of streams the provider allows.</p>
	 */
	private static final ConcurrentHashMap<Timeouts, HttpClient> CLIENTS = new ConcurrentHashMap<>();

	private final Engine engine;
	private final RequestContext ctx;
	private final String configured;
	private Duration connectTimeout;
	private Duration readTimeout;

	/**
	 * @param configured the provider URL when the operator configured it, such
	 *        as the venue's Ollama URL, whose requests pass the address policy
	 *        ({@link Engine#requireOutboundHttp(RequestContext, String, String, String)});
	 *        null when a caller named it or it is a hosted provider's own
	 */
	ModelHttpClientBuilder(Engine engine, RequestContext ctx, String configured) {
		this.engine = engine;
		this.ctx = ctx;
		this.configured = configured;
	}

	@Override public Duration connectTimeout() { return connectTimeout; }
	@Override public Duration readTimeout() { return readTimeout; }
	@Override public HttpClientBuilder connectTimeout(Duration timeout) { connectTimeout = timeout; return this; }
	@Override public HttpClientBuilder readTimeout(Duration timeout) { readTimeout = timeout; return this; }

	@Override public HttpClient build() {
		HttpClient client = CLIENTS.computeIfAbsent(new Timeouts(connectTimeout, readTimeout), timeouts ->
			new JdkHttpClientBuilder()
				.httpClientBuilder(java.net.http.HttpClient.newBuilder().version(Version.HTTP_1_1))
				.connectTimeout(timeouts.connect()).readTimeout(timeouts.read()).build());
		return new HttpClient() {
			private void require(HttpRequest request) {
				try {
					engine.requireOutboundHttp(ctx, request.method().name(), request.url(), configured);
				} catch (CoviaException refused) {
					// The refusal is final: langchain4j retries anything not marked
					// so. LangChainAdapter.providerFailure reports the refusal itself.
					throw new NonRetriableException(refused);
				}
			}
			@Override public SuccessfulHttpResponse execute(HttpRequest request) {
				require(request);
				try {
					return client.execute(request);
				} catch (IllegalArgumentException e) {
					throw unsendable();
				}
			}
			@Override public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
				try {
					require(request);
					return client.executeAsync(request).exceptionallyCompose(e ->
						CompletableFuture.failedFuture(isUnsendable(e) ? unsendable() : e));
				} catch (IllegalArgumentException e) {
					return CompletableFuture.failedFuture(unsendable());
				} catch (RuntimeException e) {
					return CompletableFuture.failedFuture(e);
				}
			}
			@Override public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
				require(request);
				try {
					client.execute(request, parser, listener);
				} catch (IllegalArgumentException e) {
					throw unsendable();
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
