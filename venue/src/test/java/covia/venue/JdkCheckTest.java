package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/** Which JDKs a venue warns about when it starts. */
public class JdkCheckTest {

	private static List<String> faults(String jdk, String arch, String... jvmArgs) {
		return JdkCheck.faults(Runtime.Version.parse(jdk), arch, List.of(jvmArgs));
	}

	@Test
	public void warnsOfAJdkWithoutTheBase64Fix() {
		for (String jdk : List.of("25.0.5+8-LTS", "26.0.1", "27.0.1+9", "27.0.1.0.3")) {
			List<String> expected = List.of(JdkCheck.BASE64_OVERFLOW.formatted(jdk));
			assertEquals(expected, faults(jdk, "amd64"));
			assertEquals(expected, faults(jdk, "x86_64", "-Xmx1g"), "macOS names the architecture so");
		}
	}

	@Test
	public void acceptsAJdkWithTheBase64Fix() {
		for (String jdk : List.of("25.0.5.1+2-LTS", "25.0.6", "27.0.1.1+4", "27.0.2", "28-ea+20")) {
			assertEquals(List.of(), faults(jdk, "amd64"), jdk);
		}
	}

	/** Java before 25 runs with a warning: alone on a JDK with the fix, and beside the fault on one without. */
	@Test
	public void warnsOfAJdkOlderThanRecommended() {
		for (String jdk : List.of("21.0.13.1+2-1-24.04.1-Ubuntu", "21.0.14+7", "24.0.2+12")) {
			assertEquals(List.of(JdkCheck.OLDER_THAN_RECOMMENDED.formatted(jdk)), faults(jdk, "aarch64"), jdk);
		}
		assertEquals(List.of(JdkCheck.OLDER_THAN_RECOMMENDED.formatted("21.0.14+7")), faults("21.0.14+7", "amd64"));
		for (String jdk : List.of("21.0.13+9", "21.0.13.0.3", "24.0.2+12")) {
			assertEquals(List.of(JdkCheck.OLDER_THAN_RECOMMENDED.formatted(jdk), JdkCheck.BASE64_OVERFLOW.formatted(jdk)),
				faults(jdk, "amd64"), jdk);
		}
		assertEquals(List.of(), faults("25.0.3+9", "aarch64"));
	}

	@Test
	public void theBase64FaultIsOfX64WithItsFastDecoderOn() {
		assertEquals(List.of(), faults("25.0.5+8", "aarch64"));
		assertEquals(List.of(), faults("25.0.5+8", "amd64", JdkCheck.NO_BASE64_INTRINSICS));
	}

	/** However a venue is started: in covia.jar, by VenueServer or on an embedder's own host. */
	@Test
	public void startingAnEngineChecksTheJdk() {
		assertNotNull(TestEngine.ENGINE);
		assertTrue(JdkCheck.DONE.get());
	}

	@Test
	public void warnsOfLateTimeoutsOnJdk25Before2503() {
		assertEquals(List.of(JdkCheck.LATE_TIMEOUTS.formatted("25.0.2+10")), faults("25.0.2+10", "aarch64"));
		assertEquals(2, faults("25+36", "amd64").size());
		assertEquals(List.of(), faults("25.0.3+9", "aarch64"));
	}
}
