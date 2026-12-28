package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.time.Duration;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import convex.core.data.Maps;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import io.modelcontextprotocol.client.transport.HttpRequestSnapshot;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError;
import io.modelcontextprotocol.spec.McpTransportException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;

/**
 * Unit tests for {@link McpClientSession#bearerAuthCustomizer} — pure function
 * tests, no network. They pin the outbound-auth contract: the customizer
 * attaches {@code Authorization: Bearer <token>} iff a non-blank token is
 * configured. This is the client-side half of MCP auth; the venue's server-side
 * bearer handling is covered by OAuthTest / UCANBearerTransportTest.
 */
public class McpClientSessionTest {

	private static final URI ENDPOINT = URI.create("http://venue.example/mcp");

	/** Run the customizer over a fresh request builder and return the built request. */
	private static HttpRequest customize(String token) {
		HttpRequest.Builder builder = HttpRequest.newBuilder(ENDPOINT);
		McpSyncHttpClientRequestCustomizer customizer = McpClientSession.bearerAuthCustomizer(token);
		customizer.customize(builder, "POST", ENDPOINT, "{}", McpTransportContext.EMPTY);
		return builder.build();
	}

	@Test
	public void testNormalisesMcpEndpointUrls() {
		assertEquals("http://venue.example/mcp",
			McpClientSession.endpointUrl("http://venue.example"));
		assertEquals("http://venue.example/",
			McpClientSession.endpointUrl("http://venue.example/"));
		assertEquals("https://venue.example/mcp",
			McpClientSession.endpointUrl("https://venue.example/mcp/"));
		assertEquals("https://venue.example/api/mcp?tenant=alice",
			McpClientSession.endpointUrl("https://venue.example/api/mcp/?tenant=alice"));
		assertEquals("https://venue.example/gateway",
			McpClientSession.endpointUrl("https://venue.example/gateway/"));
		assertEquals("https://mcp.zapier.com/api/v1/connect",
			McpClientSession.endpointUrl("https://mcp.zapier.com/api/v1/connect"));
		assertEquals("https://mcp.stripe.com/",
			McpClientSession.endpointUrl("https://mcp.stripe.com/"));
	}

	@Test
	public void testRefusesAPaddedServerUrl() {
		assertThrows(IllegalArgumentException.class, () -> McpClientSession.endpointUrl(" https://venue.example/mcp"));
		assertThrows(IllegalArgumentException.class, () -> McpClientSession.endpointUrl("https://venue.example/mcp "));
	}

	@Test
	public void testRejectsNonHttpServerWithActionableError() {
		IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
			() -> McpClientSession.endpointUrl("did:web:venue.example"));
		assertEquals(McpClientSession.URL_NOT_HTTP, error.getMessage());
		String secret = "https://user:pw@mcp.example.com/s/tok3n#frag";
		assertFalse(assertThrows(IllegalArgumentException.class,
			() -> McpClientSession.endpointUrl(secret)).getMessage().contains("tok3n"), "a refusal never repeats the URL");
	}

	@Test
	public void testAttachesBearerWhenTokenPresent() {
		Optional<String> auth = customize("tok-123").headers().firstValue("Authorization");
		assertTrue(auth.isPresent(), "Authorization header should be set when a token is configured");
		assertEquals("Bearer tok-123", auth.get());
	}

	@Test
	public void testNoAuthHeaderWhenTokenNull() {
		assertFalse(customize(null).headers().firstValue("Authorization").isPresent(),
			"No Authorization header should be added when token is null");
	}

	@Test
	public void testNoAuthHeaderWhenTokenEmpty() {
		assertFalse(customize("").headers().firstValue("Authorization").isPresent(),
			"No Authorization header should be added when token is blank");
	}

	// ========== Failures are typed, never in the server's words ==========

	/** Server text a failure carries, which no message may quote. */
	private static final String SERVER_TEXT = "SERVER-SAYS-tok-leak-123";
	/** A server url carrying credentials, which no message may quote either. */
	private static final String URL = "https://user:pw@mcp.example.com/api/s/secret-path/mcp?key=k";
	private static final String ORIGIN = "https://mcp.example.com";

	private static <T extends Throwable> T assertMapped(Class<T> type, String message, RuntimeException cause) {
		RuntimeException failure = McpClientSession.failure(URL, McpClientSession.TOOLS_LIST, cause);
		T typed = assertInstanceOf(type, failure, "mapped type for " + cause);
		assertEquals(message, failure.getMessage());
		assertFalse(message.contains(SERVER_TEXT), message);
		assertFalse(message.contains("secret-path") || message.contains("key=k") || message.contains("pw"), message);
		assertSame(cause, failure.getCause(), "the client's failure stays as the cause");
		return typed;
	}

	@Test
	public void testFailuresAreTypedWithoutServerText() {
		String what = McpClientSession.TOOLS_LIST;
		// A JSON-RPC error quotes its code, never its message; the client wraps it on initialisation
		assertMapped(ResponseException.class, McpClientSession.JSON_RPC_ERROR.formatted(ORIGIN, what, -32601),
			new RuntimeException("Client failed to initialize by explicit API call",
				new McpError(new JSONRPCError(-32601, "Method not found " + SERVER_TEXT, SERVER_TEXT))));

		HttpRequestSnapshot request = new HttpRequestSnapshot(URI.create(URL), "POST",
			HttpHeaders.of(java.util.Map.of(), (a, b) -> true));
		HttpResponse.ResponseInfo unauthorised = new HttpResponse.ResponseInfo() {
			@Override public int statusCode() { return 401; }
			@Override public HttpHeaders headers() { return HttpHeaders.of(java.util.Map.of(), (a, b) -> true); }
			@Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
		};
		ResponseException refused = assertMapped(ResponseException.class, McpClientSession.CREDENTIAL_REFUSED.formatted(ORIGIN, what, " (HTTP 401)"),
			new McpHttpClientTransportAuthorizationException(SERVER_TEXT, request, unauthorised));
		assertEquals(McpClientSession.CREDENTIAL_REFUSED_CODE, refused.failureCode());
		assertEquals(Maps.of(Fields.SERVER, ORIGIN, Fields.HTTP_STATUS, 401), refused.failureInfo());

		assertMapped(ResponseException.class, McpClientSession.BAD_ANSWER.formatted(ORIGIN, what),
			new McpTransportException("Received unexpected status code: 500, response body: " + SERVER_TEXT));
		assertMapped(ResponseException.class, McpClientSession.BAD_ANSWER.formatted(ORIGIN, what),
			new McpTransportException("Error deserializing JSON-RPC message: " + SERVER_TEXT,
				new java.io.IOException(SERVER_TEXT)));

		assertMapped(UnavailableException.class, McpClientSession.SESSION_LOST.formatted(ORIGIN, what),
			new McpTransportSessionNotFoundException(SERVER_TEXT));
		assertMapped(UnavailableException.class, McpClientSession.UNREACHABLE.formatted(ORIGIN, what),
			new RuntimeException(new java.util.concurrent.TimeoutException(SERVER_TEXT)));
		assertMapped(UnavailableException.class, McpClientSession.UNREACHABLE.formatted(ORIGIN, what),
			new RuntimeException("Client failed to initialize", new java.net.ConnectException(SERVER_TEXT)));
	}

	/** A tool call that ends without its answer says whether the server received it, so whether the tool may have run. */
	@Test
	public void testAnUnansweredToolCallSaysWhetherItWasSent() {
		String what = McpClientSession.TOOL_CALL.formatted("lookup");
		Duration limit = Duration.ofMinutes(90);
		RuntimeException timeout = new RuntimeException(new java.util.concurrent.TimeoutException(SERVER_TEXT));
		RuntimeException broken = new RuntimeException(new java.io.IOException(SERVER_TEXT));
		RuntimeException refused = new RuntimeException(new java.net.ConnectException(SERVER_TEXT));

		assertUnanswered(McpClientSession.NO_ANSWER.formatted(ORIGIN, what, "90 minutes"), McpClientSession.NO_RESPONSE_CODE,
			McpClientSession.failure(URL, what, limit, true, timeout));
		assertUnanswered(McpClientSession.CONNECTION_LOST.formatted(ORIGIN, what), McpClientSession.NO_RESPONSE_CODE,
			McpClientSession.failure(URL, what, limit, true, broken));
		// A gateway's 504, or what is not MCP: the session had opened, so the url is not at fault
		RuntimeException gateway = new McpTransportException(SERVER_TEXT);
		assertUnanswered(McpClientSession.NOT_AN_ANSWER.formatted(ORIGIN, what), McpClientSession.NO_RESPONSE_CODE,
			McpClientSession.failure(URL, what, limit, true, gateway));
		assertEquals(McpClientSession.BAD_ANSWER.formatted(ORIGIN, what),
			assertInstanceOf(ResponseException.class, McpClientSession.failure(URL, what, limit, false, gateway)).getMessage());
		// No connection was made, or the session never opened: the call did not leave
		assertUnanswered(McpClientSession.NOT_SENT.formatted(ORIGIN, what), McpClientSession.NOT_SENT_CODE,
			McpClientSession.failure(URL, what, limit, true, refused));
		assertUnanswered(McpClientSession.NOT_SENT.formatted(ORIGIN, what), McpClientSession.NOT_SENT_CODE,
			McpClientSession.failure(URL, what, limit, false, timeout));
	}

	private static void assertUnanswered(String message, String code, RuntimeException failure) {
		UnavailableException typed = assertInstanceOf(UnavailableException.class, failure);
		assertEquals(message, typed.getMessage());
		assertFalse(message.contains(SERVER_TEXT) || message.contains("secret-path"), message);
		assertEquals(code, typed.failureCode());
		assertEquals(Maps.of(Fields.SERVER, ORIGIN), typed.failureInfo());
	}

	@Test
	public void testALimitIsWordedInItsLargestWholeUnit() {
		assertEquals("1 hour", McpClientSession.span(Duration.ofHours(1)));
		assertEquals("90 minutes", McpClientSession.span(Duration.ofMinutes(90)));
		assertEquals("1 second", McpClientSession.span(Duration.ofSeconds(1)));
		assertEquals("1500 ms", McpClientSession.span(Duration.ofMillis(1500)));
	}

	@Test
	public void testExpectedAndUnexpectedFailuresPassThrough() {
		InvalidInputException expected = new InvalidInputException("server is required");
		assertSame(expected, McpClientSession.failure(URL, McpClientSession.TOOLS_LIST, expected));
		IllegalStateException bug = new IllegalStateException(SERVER_TEXT);
		assertSame(bug, McpClientSession.failure(URL, McpClientSession.TOOLS_LIST, bug));
	}
}
