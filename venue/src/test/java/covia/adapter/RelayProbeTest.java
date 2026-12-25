package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class RelayProbeTest {
	private static final String PROBE = ModelStream.PROBE_LINE;

	@Test void fragmentedProbeDoesNotAdvanceTheClock() {
		ModelStream stream = new ModelStream();
		for (byte b : (PROBE + PROBE).getBytes(StandardCharsets.US_ASCII))
			assertEquals(0, stream.providerBytes(ByteBuffer.wrap(new byte[] { b })));
	}

	@Test void providerCommentsToolBytesAndPartialMatchesAllCount() {
		String provider = ":\n: keep-alive\n:covia-relay-probes\n" + "data: " + PROBE + "\n";
		byte[] wire = (PROBE + provider + PROBE).getBytes(StandardCharsets.US_ASCII);
		for (int i = 0; i <= wire.length; i++) {
			ModelStream stream = new ModelStream();
			ByteBuffer rest = ByteBuffer.wrap(wire, i, wire.length-i).asReadOnlyBuffer();
			assertEquals(provider.length(), stream.providerBytes(ByteBuffer.wrap(wire, 0, i)) + stream.providerBytes(rest));
			assertEquals(i, rest.position());
		}
	}
}
