package covia.venue.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;
import covia.exception.InvalidInputException;

/** What a relay's messages say, and requests put together from their pieces. */
class RelayWireTest {

	private static final AString ID = Strings.create("c1"), OTHER = Strings.create("c2");
	private static final RelayRequest REQUEST = new RelayRequest("mcp", "POST", Map.of("Authorization", "Bearer secret"), "one two");

	private static AMap<AString, ACell> piece(AString id, AMap<AString, ACell> head, String body, boolean more) {
		AMap<AString, ACell> piece = RelayWire.whole(id, head, body);
		return RelayWire.parse(RelayWire.print(more ? piece.assoc(Fields.MORE, CVMBool.TRUE) : piece));
	}

	@Test void aRequestIsWholeOnlyWithItsLastPiece() {
		RelayWire.Requests requests = new RelayWire.Requests(RelaySettings.DEFAULT);
		assertNull(requests.add(ID, piece(ID, RelayWire.head(REQUEST), "one ", true)));
		assertNull(requests.add(OTHER, piece(OTHER, RelayWire.head(REQUEST), "other ", true)));
		RelayWire.Arriving whole = requests.add(ID, piece(ID, Maps.empty(), "two", false));
		assertEquals(REQUEST, RelayWire.request(whole.head, whole.body()));
	}

	@Test void aCancelledRequestIsForgotten() {
		RelayWire.Requests requests = new RelayWire.Requests(RelaySettings.DEFAULT);
		requests.add(ID, piece(ID, RelayWire.head(REQUEST), "one ", true));
		assertNull(requests.add(ID, Maps.of(Fields.ID, ID, Fields.CANCELLED, CVMBool.TRUE)));
		// What comes after is a piece without a beginning
		RelayWire.Arriving rest = requests.add(ID, piece(ID, Maps.empty(), "two", false));
		assertThrows(InvalidInputException.class, () -> RelayWire.request(rest.head, rest.body()));
	}

	@Test void aRequestTooLargeKeepsItsSizeAndNotItsBody() {
		RelayWire.Requests requests = new RelayWire.Requests(RelaySettings.DEFAULT.withSizes(5, 5, 100));
		requests.add(ID, piece(ID, RelayWire.head(REQUEST), "1234", true));
		RelayWire.Arriving whole = requests.add(ID, piece(ID, Maps.empty(), "5678", false));
		assertEquals(8, whole.bytes());
		assertEquals("", whole.body());
	}

	@Test void tooManyUnfinishedRequestsAreRefused() {
		RelayWire.Requests requests = new RelayWire.Requests(RelaySettings.DEFAULT.withCalls(1, 100, 100));
		assertThrows(InvalidInputException.class, () -> {
			for (int i = 0; i < 100; i++) {
				AString id = Strings.create("c" + i);
				requests.add(id, piece(id, RelayWire.head(REQUEST), "1", true));
			}
		});
	}

	@Test void malformedMessagesAreRefusedWithoutRepeatingThem() {
		for (String text : new String[] {"", "secret", "[\"secret\"]", "{\"secret\":"}) {
			String message = assertThrows(InvalidInputException.class, () -> RelayWire.parse(text)).getMessage();
			assertFalse(message.contains("secret"), message);
		}
		assertThrows(InvalidInputException.class, () -> RelayWire.id(Maps.empty()));
		assertThrows(InvalidInputException.class, () -> RelayWire.answer(Maps.of(Fields.STATUS, CVMLong.create(42)), ""));
		assertThrows(InvalidInputException.class, () -> RelayWire.answer(Maps.of(Fields.STATUS, CVMLong.create(200),
			Fields.HEADERS, Maps.of("X", CVMLong.ONE)), ""));
		assertThrows(InvalidInputException.class, () -> RelayWire.isReady(Maps.of(Fields.READY, CVMBool.TRUE, Fields.VERSION, CVMLong.create(99))));
	}

	@Test void whatIsCarriedIsNotPrinted() {
		assertFalse(REQUEST.toString().contains("secret"));
		assertFalse(new RelayAnswer(200, Map.of("X", "secret"), "secret").toString().contains("secret"));
		assertEquals("Bearer secret", REQUEST.header("authorization"));
		assertTrue(RelayAnswer.error(503, "Gone").body().contains("Gone"));
	}
}
