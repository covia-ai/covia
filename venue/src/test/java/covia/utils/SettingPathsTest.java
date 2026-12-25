package covia.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Set;

import org.junit.jupiter.api.Test;

import convex.core.data.Maps;

/** A refusal's place for a setting names nothing that was typed. */
class SettingPathsTest {

	@Test void anEntryIsNamedByItsPlaceInAlphabeticalOrder() {
		Set<String> names = Set.of("beta", "Gamma", "alpha");
		assertEquals("bots[1 of 3 by name]", SettingPaths.entry("bots", names, "alpha"));
		assertEquals("bots[3 of 3 by name]", SettingPaths.entry("bots", names, "Gamma"), "case is ignored");
	}

	@Test void theFirstUnknownSettingIsRefusedWithTheOneProbablyMeant() {
		Set<String> known = Set.of("port", "host");
		assertNull(SettingPaths.unknown("adapters.x", Maps.of("port", 1), known));
		assertEquals("adapters.x: " + SettingPaths.UNKNOWN.formatted("2 of 3 by name", NearestNames.DID_YOU_MEAN.formatted("port"), "host, port"),
			SettingPaths.unknown("adapters.x", Maps.of("host", 1, "zebra", 1, "ports", 1), known));
		assertEquals(SettingPaths.UNKNOWN.formatted("1 of 1 by name", "", "host, port"),
			SettingPaths.unknown("", Maps.of("zebra", 1), known), "the caller adds the path");
	}
}
