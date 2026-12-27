package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;

/** How a zone is read from a setting and named to a reader. */
class TimeZonesTest {

	private static final Instant SOUTHERN_SUMMER = Instant.parse("2026-12-17T00:00:00Z");
	private static final Instant SOUTHERN_WINTER = Instant.parse("2026-06-17T00:00:00Z");

	@Test
	void aRegionIsNamedWithItsOffsetThen() {
		ZoneId sydney = ZoneId.of("Australia/Sydney");
		assertEquals("Australia/Sydney, UTC+11", TimeZones.describe(sydney, SOUTHERN_SUMMER));
		assertEquals("Australia/Sydney, UTC+10", TimeZones.describe(sydney, SOUTHERN_WINTER), "its clock change included");
		assertEquals("Asia/Kolkata, UTC+05:30", TimeZones.describe(ZoneId.of("Asia/Kolkata"), SOUTHERN_SUMMER));
	}

	@Test
	void anOffsetIsNamedByItselfAlone() {
		assertEquals("UTC", TimeZones.describe(ZoneId.of("UTC"), SOUTHERN_SUMMER));
		assertEquals("UTC", TimeZones.describe(ZoneId.of("Z"), SOUTHERN_SUMMER));
		assertEquals("UTC-03", TimeZones.describe(ZoneId.of("-03:00"), SOUTHERN_SUMMER));
	}

	@Test
	void onlyAZoneJavaReadsIsOne() {
		assertEquals(ZoneId.of("Europe/London"), TimeZones.parse(Strings.create("Europe/London")));
		assertNull(TimeZones.parse(Strings.create("Sydney")));
		assertNull(TimeZones.parse(CVMLong.create(11)));
		assertNull(TimeZones.problem(Strings.create("+11:00")));
		assertEquals(TimeZones.NOT_A_ZONE.formatted("BST"), TimeZones.problem(Strings.create("BST")));
	}
}
