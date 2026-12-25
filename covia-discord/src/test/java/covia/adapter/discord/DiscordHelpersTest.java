package covia.adapter.discord;

import static covia.adapter.SettingRefusals.assertNothingTyped;
import static covia.adapter.SettingRefusals.TYPED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.ACell;
import convex.core.data.AMap;
import covia.utils.SettingPaths;
import covia.exception.ConfigurationException;
import covia.utils.NearestNames;
import covia.venue.Engine;
import covia.venue.TestEngine;

/**
 * The Discord module's helpers, called directly. Bots running against a venue
 * are in {@link DiscordAdapterTest}.
 */
class DiscordHelpersTest {
	private static final AString OWNER = Strings.create("did:test:discord:owner");

	private static final AMap<AString, ACell> GOOD = Maps.of("token", "t", "user", OWNER, "agent", "a");

	@Test void aRefusalNeverRepeatsWhatWasTyped() {
		assertNothingTyped(DiscordAdapter::new, Maps.of(TYPED, TYPED), Maps.of("apiUrl", "ftp://" + TYPED), Maps.of("bots", TYPED));
		for (ACell bot : new ACell[] {Strings.create(TYPED), Maps.empty(), GOOD.assoc(Strings.create(TYPED), Strings.create(TYPED)), GOOD.assoc(Strings.create("user"), Strings.create(TYPED)), GOOD.assoc(Strings.create("allow"), Vectors.of(Maps.of(TYPED, 1))), GOOD.assoc(Strings.create("reply"), Maps.of(TYPED, 1))}) {
			assertNothingTyped(DiscordAdapter::new, Maps.of("bots", Maps.of(TYPED, bot)));
		}
		assertNothingTyped(DiscordAdapter::new, Maps.of("bots", Maps.of(TYPED + " x", GOOD)));
	}

	@Test void botTokenIsAcceptedBareOrWithItsScheme() {
		assertEquals("abc.def.ghi", DiscordAdapter.rawToken("abc.def.ghi"), "a bare token is used as it is");
		assertEquals("abc.def.ghi", DiscordAdapter.rawToken("Bot abc.def.ghi"), "the header form loses its scheme");
		assertEquals("abc.def.ghi", DiscordAdapter.rawToken("bot abc.def.ghi"), "the scheme is matched in any case");
		assertEquals("abc.def.ghi", DiscordAdapter.rawToken("  Bot   abc.def.ghi\n"), "surrounding whitespace is dropped");
		assertEquals("Bottle.token", DiscordAdapter.rawToken("Bottle.token"), "only the scheme and its space are taken off");
		assertEquals(null, DiscordAdapter.rawToken(null));
	}

	@Test void validatesSpecsAndDoesNotLeakToken() {
		assertThrows(IllegalArgumentException.class, () -> BotSpec.parse("at", "x", Maps.of("user", OWNER, "agent", "a"), false));
		assertThrows(IllegalArgumentException.class, () -> BotSpec.parse("at", "x", Maps.of("token", "t", "user", OWNER, "agent", "a", "operation", "o"), false));
		assertEquals("at: " + SettingPaths.UNKNOWN.formatted("2 of 4 by name", NearestNames.DID_YOU_MEAN.formatted("greeting"), "agent, allow, greeting, mentionOnly, open, operation, reply, token, user"),
			assertThrows(IllegalArgumentException.class, () -> BotSpec.parse("at", "x",
				Maps.of("token", "t", "user", OWNER, "agent", "a", "greting", "hi"), true)).getMessage(),
			"a near miss names the bot setting meant");
		BotSpec s = BotSpec.parse("at", "x", Maps.of("token", "s/DISCORD", "user", OWNER, "agent", "a", "allow", Vectors.of("123", "@Alice")), true);
		assertTrue(s.mentionOnly());
		assertTrue(s.allows("123", null));
		assertTrue(s.allows("9", "ALICE"));
		assertFalse(s.allows("9", "bob"));
		assertFalse(s.toString().contains("DISCORD"));
		DiscordAdapter fresh = new DiscordAdapter();
		assertEquals(DiscordAdapter.STATE_PATH_FIXED, assertThrows(ConfigurationException.class,
			() -> fresh.configure(Maps.of("statePath", "w/elsewhere"), false)).getMessage());
		assertEquals(DiscordAdapter.API_URL_NOT_HTTP, assertThrows(ConfigurationException.class,
			() -> fresh.configure(Maps.of("apiUrl", "ftp://x"), false)).getMessage());
		assertEquals("adapters.discord: " + SettingPaths.UNKNOWN.formatted("1 of 1 by name", "", "apiUrl, bots, enabled"), assertThrows(ConfigurationException.class,
			() -> fresh.configure(Maps.of("unknown", true), true)).getMessage());
		assertEquals("adapters.discord: " + SettingPaths.UNKNOWN.formatted("1 of 1 by name", NearestNames.DID_YOU_MEAN.formatted("apiUrl"), "apiUrl, bots, enabled"),
			assertThrows(ConfigurationException.class,
				() -> fresh.configure(Maps.of("apiurl", "https://x"), true)).getMessage(), "a near miss names the setting meant");
		// The bot parser also reads create input, so its refusal is rethrown here as configuration
		ConfigurationException badBot = assertThrows(ConfigurationException.class,
			() -> fresh.configure(Maps.of("bots", Maps.of("main", Maps.empty())), false));
		assertInstanceOf(IllegalArgumentException.class, badBot.getCause());
		fresh.close();
	}

	@Test void aBotsUserMayBeAUserOfTheVenueInShortForm() {
		BotSpec spec = BotSpec.parse("at", "x", Maps.of("token", "t", "user", "u:bob", "agent", "a"), false);
		assertEquals(TestEngine.ENGINE.managedUserDID(Strings.create("bob")), spec.userDID(TestEngine.ENGINE));
		BotSpec malformed = BotSpec.parse("at", "x", Maps.of("token", "t", "user", "u:b@d", "agent", "a"), false);
		ConfigurationException refused = assertThrows(ConfigurationException.class, () -> malformed.userDID(TestEngine.ENGINE));
		assertEquals(Engine.CONFIGURED_PRINCIPAL.formatted("the bot's user"), refused.getMessage());
	}
}
