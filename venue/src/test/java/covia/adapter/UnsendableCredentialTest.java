package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.net.http.HttpRequest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.venue.Credentials;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.TestServer;

/**
 * A stored secret that no HTTP header can hold is refused by its name before a
 * client sees it, since clients refuse it in words that repeat it.
 */
public class UnsendableCredentialTest {

	private static final String BROKEN = "made-up-key\nmore";

	@Test void operationsRefuseItByName(TestInfo info) {
		Engine engine = TestServer.ENGINE;
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
		engine.jobs().invokeOperation("v/ops/secret/set", Maps.of(Fields.NAME, "BROKEN", Fields.VALUE, BROKEN), ctx).awaitResult(20_000);
		ACell url = Strings.create(TestServer.BASE_URL), ref = Strings.create("s/BROKEN");
		AMap<AString, AMap<AString, ACell>> calls = Maps.of(
			"v/ops/http/get", Maps.of("url", url, "bearerSecret", ref),
			"v/ops/http/post", Maps.of("url", url, "secretHeaders", Maps.of("X-Key", ref)),
			"v/ops/mcp/tools-list", Maps.of(Fields.SERVER, url, "bearerSecret", ref),
			"v/ops/a2a/raw/agent-card", Maps.of("url", url, "bearerSecret", ref));
		for (var call : calls.entrySet()) {
			String operation = call.getKey().toString();
			String message = assertThrows(RuntimeException.class,
				() -> engine.jobs().invokeOperation(operation, call.getValue(), ctx).awaitResult(20_000), operation).getMessage();
			assertEquals(Credentials.NOT_SENDABLE.formatted("'s/BROKEN'"), message, operation);
		}
	}

	@Test void aLiteralIsNotRepeated() {
		String message = assertThrows(InvalidInputException.class, () -> Credentials.sendable(BROKEN, null)).getMessage();
		assertFalse(message.contains("made-up"), message);
	}

	/** Exactly what the JDK's client would refuse is refused. */
	@Test void agreesWithTheJdkClient() {
		for (int c = 0; c < 0x200; c++) {
			String value = "a" + (char) c + "b";
			boolean sent;
			try {
				HttpRequest.newBuilder(URI.create("http://localhost/")).header("X-Key", value);
				sent = true;
			} catch (IllegalArgumentException e) {
				sent = false;
			}
			assertEquals(sent, Credentials.isHeaderValue(value), "character " + c);
		}
	}
}
