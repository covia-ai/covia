package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import covia.exception.ConfigurationException;

/**
 * Tests for venue {@link Config} default-resolution getters — in particular the
 * venue-level default LLM provider / transition op knobs that replace
 * hardcoded constants in {@code AgentAdapter}.
 */
public class ConfigTest {

	@Test
	public void listenerDefaultsFollowTheWholeList() {
		assertEquals(List.of(), new Config(null).getBindAddresses());
		assertEquals(List.of("localhost"), new Config(Maps.of(Config.BIND_ADDRESS, "localhost")).getBindAddresses());
		Config local = new Config(Maps.of(Config.STRICT_CONFIG, true, Config.BIND_ADDRESSES,
			Vectors.of("127.0.0.1", "0:0:0:0:0:0:0:1")));
		assertFalse(local.isRateLimitEnabled());
		assertTrue(local.isAllowPrivateNetwork());
		assertTrue(local.getHostPolicy().enforced());
		assertTrue(local.getCorsPolicy().loopback());

		for (var hosts : List.of(Vectors.of("127.0.0.1", "10.0.0.5"), Vectors.of("10.0.0.5", "::1"))) {
			Config mixed = new Config(Maps.of(Config.BIND_ADDRESSES, hosts));
			assertEquals(hosts.get(0).toString(), mixed.getBindAddress());
			assertEquals(List.of(hosts.get(0).toString(), hosts.get(1).toString()), mixed.getBindAddresses());
			assertTrue(mixed.isRateLimitEnabled());
			assertFalse(mixed.isAllowPrivateNetwork());
			assertFalse(mixed.getHostPolicy().enforced());
			assertTrue(mixed.getCorsPolicy().anyOrigin());
		}
	}

	@Test
	public void listenerListRequiresDistinctExplicitAddresses() {
		for (ACell bad : new ACell[] {null, Strings.create("127.0.0.1"), Vectors.empty(), Vectors.of(1),
				Vectors.of(""), Vectors.of("not-an-address"), Vectors.of(":::"),
				Vectors.of("0.0.0.0"), Vectors.of("127.0.0.1", "::"),
				Vectors.of("::1", "0:0:0:0:0:0:0:1"), Vectors.of("127.0.0.1", "127.0.0.1")}) {
			assertThrows(ConfigurationException.class, () -> new Config(Maps.of(Config.BIND_ADDRESSES, bad)));
		}
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.BIND_ADDRESS, "127.0.0.1", Config.BIND_ADDRESSES, Vectors.of("::1"))));
	}

	@Test
	public void testReadOnlyRecordingDefaultsOffAndCanBeForced() {
		assertFalse(new Config(null).isRecordReadOnlyOperations());
		assertTrue(new Config(Maps.of(
			Config.RECORD_READ_ONLY_OPERATIONS, CVMBool.TRUE))
			.isRecordReadOnlyOperations());
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.RECORD_READ_ONLY_OPERATIONS, Strings.create("yes"))));
	}

	@Test
	public void testUserAutoCreateDefaultsOffAndCanBeEnabled() {
		assertFalse(new Config(null).isUserAutoCreate());
		assertTrue(new Config(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, CVMBool.TRUE)))
			.isUserAutoCreate());
	}

	@Test
	public void testDefaultLlmOperationFallback() {
		// Unset → the built-in balanced model preset.
		assertEquals("v/models/anthropic/claude-sonnet-5-6",
			new Config(null).getDefaultLlmOperation().toString());
	}

	@Test
	public void testDefaultLlmOperationOverride() {
		// Operator sets a different default provider for the whole venue.
		Config c = new Config(Maps.of(
			Config.DEFAULT_LLM_OPERATION, Strings.create("v/ops/langchain/anthropic")));
		assertEquals("v/ops/langchain/anthropic", c.getDefaultLlmOperation().toString());
	}

	@Test
	public void testDefaultTransitionOpFallback() {
		assertEquals("v/ops/llmagent/chat",
			new Config(null).getDefaultTransitionOp().toString());
	}

	@Test
	public void testMaxToolIterationsDefaultAndOverride() {
		// Unset → the default; operator-configured value wins; malformed known values fail.
		assertEquals(Config.DEFAULT_MAX_TOOL_ITERATIONS, new Config(null).getMaxToolIterations());
		assertEquals(17, new Config(Maps.of(
			Config.MAX_TOOL_ITERATIONS, convex.core.data.prim.CVMLong.create(17)))
			.getMaxToolIterations());
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.MAX_TOOL_ITERATIONS, convex.core.data.prim.CVMLong.create(0))));
	}

	/** The venue's time zone is the one it is given, else the host's; one Java cannot read fails at start. */
	@Test
	public void testTimeZoneIsConfiguredOrTheHosts() {
		assertEquals(java.time.ZoneId.systemDefault(), new Config(Maps.empty()).getTimeZone());
		assertFalse(new Config(Maps.empty()).isTimeZoneConfigured());
		Config sydney = new Config(Maps.of(Config.TIMEZONE, Strings.create("Australia/Sydney")));
		assertEquals(java.time.ZoneId.of("Australia/Sydney"), sydney.getTimeZone());
		assertTrue(sydney.isTimeZoneConfigured());
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(Config.TIMEZONE, Strings.create("Sydney"))));
	}

	@Test
	public void testDynamicModulesPolicy() {
		// Off by default, staging dir "modules", staging-only.
		Config none = new Config(null);
		assertFalse(none.isDynamicModulesEnabled());
		assertEquals("modules", none.getDynamicModulesDir());
		assertFalse(none.isDynamicModulesAnyPath());

		Config on = new Config(Maps.of(Config.DYNAMIC_MODULES, Maps.of(
			Config.ENABLED, CVMBool.TRUE,
			Strings.create("dir"), Strings.create("/opt/covia/modules"),
			Strings.create("anyPath"), CVMBool.TRUE)));
		assertTrue(on.isDynamicModulesEnabled());
		assertEquals("/opt/covia/modules", on.getDynamicModulesDir());
		assertTrue(on.isDynamicModulesAnyPath());

		// Malformed known fields always fail; unknown fields fail under strictConfig.
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.DYNAMIC_MODULES, Maps.of(Config.ENABLED, Strings.create("yes")))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.DYNAMIC_MODULES, Maps.of(Strings.create("dir"), Strings.create("")))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.DYNAMIC_MODULES, Strings.create("true"))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.STRICT_CONFIG, CVMBool.TRUE,
			Config.DYNAMIC_MODULES, Maps.of(Strings.create("anypath"), CVMBool.TRUE))));
	}

	@Test
	public void testA2ACardSkills() {
		AMap<AString, ACell> skill = Maps.of("id", "quote", "name", "Quotes", "description", "Prices a job");
		new Config(cardSkills(Vectors.of(skill)).assoc(Config.STRICT_CONFIG, CVMBool.TRUE));
		// Malformed always fails; an unknown field fails under strictConfig.
		assertThrows(ConfigurationException.class, () -> new Config(cardSkills(Vectors.of(Maps.of("id", "quote")))));
		AMap<AString, ACell> unknown = cardSkills(Vectors.of(skill.assoc(Strings.create("tag"), Strings.create("x"))));
		new Config(unknown);
		assertThrows(ConfigurationException.class, () -> new Config(unknown.assoc(Config.STRICT_CONFIG, CVMBool.TRUE)));
	}

	private static AMap<AString, ACell> cardSkills(ACell skills) {
		return Maps.of(Config.A2A, Maps.of("agentInfo", Maps.of("skills", skills)));
	}

	@Test
	public void testUnknownFieldsWarnUnlessStrict() {
		// Compatibility default: a field from a newer runtime is retained and ignored.
		Config compatible = new Config(Maps.of(
			Strings.create("futureFeature"), Strings.create("value")));
		assertEquals("value",
			compatible.getMap().get(Strings.create("futureFeature")).toString());

		ConfigurationException strict = assertThrows(ConfigurationException.class,
			() -> new Config(Maps.of(
				Config.STRICT_CONFIG, CVMBool.TRUE,
				Strings.create("futureFeature"), Strings.create("value"))));
		assertTrue(strict.getMessage().contains("venue.futureFeature"));

		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.STRICT_CONFIG, CVMBool.TRUE,
			Config.RATE_LIMIT, Maps.of(Strings.create("rsp"), 10L))));
	}

	@Test
	public void testMcpBlock() {
		assertEquals(Config.DEFAULT_OUTBOUND_TOOL_CALL_TIMEOUT, new Config(null).getMCPOutboundToolCallTimeout());
		assertEquals(Config.DEFAULT_OUTBOUND_TOOL_CALL_TIMEOUT, new Config(Maps.of(Config.MCP, Maps.empty())).getMCPOutboundToolCallTimeout());

		// Every documented key is known, so strictConfig accepts it
		Config set = new Config(Maps.of(Config.STRICT_CONFIG, CVMBool.TRUE, Config.MCP, Maps.of(
			"toolCallTimeout", 60_000, "anonymousToolCallTimeout", 10_000, "keepAliveInterval", 5_000,
			"maxConcurrentToolCalls", 4, Config.OUTBOUND_TOOL_CALL_TIMEOUT, 7_200_000)));
		assertEquals(7_200_000, set.getMCPOutboundToolCallTimeout());

		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.MCP, Maps.of(Config.OUTBOUND_TOOL_CALL_TIMEOUT, 0))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.MCP, Maps.of(Config.OUTBOUND_TOOL_CALL_TIMEOUT, Strings.create("1h")))));
	}

	@Test
	public void testSchedulerBlock() {
		Config dflt = new Config(null);
		assertFalse(dflt.isTrackScheduledJobs(), "scheduled fires are transient unless configured");
		assertFalse(dflt.isForceTrackScheduledJobs());
		assertEquals(Config.DEFAULT_SCHEDULER_MAX_CONCURRENCY, dflt.getSchedulerMaxConcurrency());

		Config set = new Config(Maps.of(Config.SCHEDULER, Maps.of(
			Config.TRACK_JOBS, CVMBool.TRUE, Config.FORCE_TRACK_JOBS, CVMBool.TRUE,
			Config.MAX_CONCURRENCY, CVMLong.create(5))));
		assertTrue(set.isTrackScheduledJobs());
		assertTrue(set.isForceTrackScheduledJobs());
		assertEquals(5, set.getSchedulerMaxConcurrency());
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.SCHEDULER, Maps.of(Config.MAX_CONCURRENCY, CVMLong.ZERO))), "at least one event starts at a time");
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.SCHEDULER, Maps.of(Config.MAX_CONCURRENCY, Strings.create("2")))));

		// Malformed values always fail; unknown keys only under strictConfig.
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.SCHEDULER, Strings.create("always"))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.SCHEDULER, Maps.of(Config.TRACK_JOBS, Strings.create("true")))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.STRICT_CONFIG, CVMBool.TRUE,
			Config.SCHEDULER, Maps.of(Strings.create("trackJob"), CVMBool.TRUE))));
	}

	@Test
	public void testKnownMalformedFieldsAlwaysFail() {
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.PORT, Strings.create("8080"))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.AUTH, Strings.create("public"))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.AUTH, Maps.of(Config.REQUIRE_AUD, Strings.create("no")))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.RATE_LIMIT, Maps.of(Strings.create("rps"), 0L))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.MCP, Maps.of(
				Config.AUTH, Maps.of(
					Config.ALLOWED_DIDS, Vectors.of("did:not valid"))))));
	}

	@Test
	public void testBearerAudienceIsRequiredUnlessTurnedOff() {
		assertTrue(new Config(Maps.of()).isRequireAud());
		assertFalse(new Config(Maps.of(
			Config.AUTH, Maps.of(Config.REQUIRE_AUD, CVMBool.FALSE))).isRequireAud());
		// The replaced audience policy is refused with its migration, whatever its value.
		for (String policy : new String[] {"verify", "require"}) {
			ConfigurationException e = assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
				Config.AUTH, Maps.of(Config.AUDIENCE, Strings.create(policy)))));
			assertTrue(e.getMessage().contains(Config.AUDIENCE_REPLACED));
		}
	}

	@Test
	public void testSupportedMcpFieldsPassStrictValidation() {
		String allowedDid = "did:web:venue.example:u:admin";
		Config strict = new Config(Maps.of(
			Config.STRICT_CONFIG, true,
			Config.MCP, Maps.of(
				Config.ENABLED, true,
				"includeAdapters", Vectors.of("covia", "user"),
				"includePathPrefixes", Vectors.of("v/ops/"),
				"serverInfo", Maps.of("name", "strict-test"),
				"servers", Maps.empty(),
				Config.AUTH, Maps.of(
					Config.REQUIRED, true,
					Config.ALLOWED_DIDS, Vectors.of(allowedDid)))));
		assertTrue(strict.isMCPAuthRequired());
		assertTrue(strict.getMCPAllowedDids().contains(allowedDid));
	}

	@Test
	public void testExtensibleAdapterConfigAllowedInStrictMode() {
		Config c = new Config(Maps.of(
			Config.STRICT_CONFIG, CVMBool.TRUE,
			Config.ADAPTERS, Maps.of(
				Strings.create("future-adapter"),
				Maps.of(Strings.create("vendorOption"), Strings.create("ok")))));
		assertEquals("ok", c.getAdapterConfig("future-adapter")
			.get(Strings.create("vendorOption")).toString());
	}

	@Test
	public void testModuleEntryNamesOnlyTheJar() {
		Config config = new Config(Maps.of(
			Config.STRICT_CONFIG, true,
			Config.MODULES, Vectors.of(Maps.of(
				"path", "modules/example.jar", "sha256", "00".repeat(32)))));
		assertTrue(config.isStrictConfig());

		// Its adapters take their settings from adapters.<name>
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.STRICT_CONFIG, true,
			Config.MODULES, Vectors.of(Maps.of(
				"path", "modules/example.jar", "config", Maps.of("vendorOption", "ok"))))));
	}

	@Test
	public void testRootPagePolicyIsUnambiguousAndSafe() {
		Config redirect = new Config(Maps.of(
			Config.ROOT_PAGE, Maps.of(
				Config.REDIRECT, Strings.create("/operator"))));
		assertEquals("/operator", redirect.getRootPage().redirect());
		assertTrue(redirect.getRootPage().isRedirect());

		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.ROOT_PAGE, Maps.empty())));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.ROOT_PAGE, Maps.of(
				Config.REDIRECT, Strings.create("//evil.example")))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.ROOT_PAGE, Maps.of(
				Config.FILE, Strings.create("definitely-not-a-real-file.html")))));
	}

	@Test
	public void testStandaloneStrictConfigIsInheritedByVenues() {
		var venues = Config.validateServerConfig(Maps.of(
			Config.STRICT_CONFIG, CVMBool.TRUE,
			Config.VENUES, Vectors.of(Maps.of(
				Config.NAME, Strings.create("Strict venue")))));
		assertEquals(1, venues.size());
		assertEquals(CVMBool.TRUE, venues.get(0).get(Config.STRICT_CONFIG));

		assertThrows(ConfigurationException.class, () -> {
			var inherited = Config.validateServerConfig(Maps.of(
				Config.STRICT_CONFIG, CVMBool.TRUE,
				Config.VENUES, Vectors.of(Maps.of(
					Strings.create("typoField"), Strings.create("value")))));
			new Config(inherited.get(0));
		});
		assertThrows(ConfigurationException.class,
			() -> Config.validateServerConfig(Maps.of(
				Config.VENUES, Strings.create("not-an-array"))));
	}

	@Test
	public void testDefaultTransitionOpOverride() {
		Config c = new Config(Maps.of(
			Config.DEFAULT_TRANSITION_OP, Strings.create("v/ops/goaltree/chat")));
		assertEquals("v/ops/goaltree/chat", c.getDefaultTransitionOp().toString());
	}

	@Test
	public void testGetAdapterConfigAbsent() {
		// No adapters section, or an adapter without a block → empty map
		assertEquals(0, new Config(null).getAdapterConfig("agent").count());
		Config c = new Config(Maps.of(Config.ADAPTERS,
			Maps.of(Strings.create("agent"), Maps.of(
				Strings.create("sessionDelete"), convex.core.data.prim.CVMBool.FALSE))));
		assertEquals(0, c.getAdapterConfig("covia").count());
	}

	@Test
	public void testGetAdapterConfigPresent() {
		Config c = new Config(Maps.of(Config.ADAPTERS,
			Maps.of(Strings.create("agent"), Maps.of(
				Strings.create("sessionDelete"), convex.core.data.prim.CVMBool.FALSE))));
		assertEquals(convex.core.data.prim.CVMBool.FALSE,
			c.getAdapterConfig("agent").get(Strings.create("sessionDelete")));
	}

	// ========== Key sources: seed and etch.key ==========

	private static final String SEED_HEX = "51".repeat(32);

	@Test
	public void testSeedComesFromConfigOrAFile(@TempDir Path dir) throws Exception {
		assertNull(new Config(null).getSeed());
		assertEquals(SEED_HEX, new Config(Maps.of(Config.SEED, SEED_HEX)).getSeed());
		Path file = dir.resolve("seed");
		Files.writeString(file, SEED_HEX + "\n");
		assertEquals(SEED_HEX, new Config(Maps.of(Config.SEED, Maps.of("file", file.toString()))).getSeed(),
			"a file's value is trimmed, as a mounted Secret's may end with a newline");
	}

	@Test
	public void testSeedSourceMistakesAreRefusedAtConfiguration(@TempDir Path dir) {
		String unset = "COVIA_TEST_UNSET_" + Long.toHexString(System.nanoTime());
		assertTrue(refusal(Maps.of(Config.SEED, Maps.of("env", unset))).endsWith(Config.KEY_SOURCE_ENV_UNSET.formatted(unset)));
		String missing = dir.resolve("missing").toString();
		assertTrue(refusal(Maps.of(Config.SEED, Maps.of("file", missing))).contains(Config.KEY_SOURCE_FILE_UNREADABLE.formatted(missing, "")));
		assertTrue(refusal(Maps.of(Config.SEED, "51".repeat(16))).endsWith(Config.KEY_SOURCE_SIZE));
		assertTrue(refusal(Maps.of(Config.SEED, Maps.of("vault", "x"))).endsWith(Config.KEY_SOURCE_SHAPE));
		assertTrue(refusal(Maps.of(Config.SEED, 42)).endsWith(Config.KEY_SOURCE_SHAPE));
	}

	@Test
	public void testStoreKeyTakesTheSameSources(@TempDir Path dir) throws Exception {
		Path file = dir.resolve("store.key");
		Files.writeString(file, "62".repeat(32) + "\n");
		Config c = new Config(Maps.of(Config.ETCH,
			Maps.of("version", 3, "cipher", "aes-256-ctr", "key", Maps.of("file", file.toString()))));
		assertTrue(c.hasEncryptedEtchPolicy());
		assertTrue(refusal(Maps.of(Config.ETCH,
			Maps.of("version", 3, "cipher", "aes-256-ctr", "key", "62".repeat(8)))).endsWith(Config.KEY_SOURCE_SIZE));
	}

	private static String refusal(convex.core.data.AMap<?, ?> config) {
		@SuppressWarnings("unchecked")
		var cfg = (convex.core.data.AMap<convex.core.data.AString, convex.core.data.ACell>) config;
		return assertThrows(ConfigurationException.class, () -> new Config(cfg)).getMessage();
	}

	@Test
	public void testEncryptedEtchPolicySignal() {
		assertFalse(new Config(null).hasEncryptedEtchPolicy());
		assertFalse(new Config(Maps.of(Config.ETCH,
			Maps.of("version", 3, "cipher", "none"))).hasEncryptedEtchPolicy());
		assertTrue(new Config(Maps.of(Config.ETCH,
			Maps.of("version", 3, "cipher", "aes-256-ctr"))).hasEncryptedEtchPolicy());
	}

	// ========== did:web alias derivation (covia#167) ==========

	@Test
	public void testWebDIDNullByDefault() {
		// No hostname configured → default "localhost" → no did:web alias.
		assertNull(new Config(null).getWebDID());
	}

	@Test
	public void testWebDIDForPublicDomain() {
		Config c = new Config(Maps.of(Config.HOSTNAME, Strings.create("venue.example.com")));
		assertEquals("did:web:venue.example.com", c.getWebDID().toString());
	}

	@Test
	public void testWebDIDRejectsNonPublicHosts() {
		// The alias is only served for a genuine public DNS name.
		assertNull(webDIDFor("localhost"), "bare localhost");
		assertNull(webDIDFor("myhost"), "dotless bare name");
		assertNull(webDIDFor("192.168.1.10"), "IPv4 literal");
		assertNull(webDIDFor("venue.example.com:8080"), "host:port form");
		assertNull(webDIDFor("[::1]"), "IPv6 literal");
	}

	private static Object webDIDFor(String host) {
		return new Config(Maps.of(Config.HOSTNAME, Strings.create(host))).getWebDID();
	}

	// ========== CORS policy (covia#267) ==========

	@Test
	public void testCorsPolicyLegacyAndDefaultForms() {
		Config.CorsPolicy defaults = new Config(null).getCorsPolicy();
		assertTrue(defaults.enabled());
		assertTrue(defaults.anyOrigin());
		assertEquals("*", defaults.allowedOriginHeader("https://anything.example"));

		Config.CorsPolicy single = new Config(Maps.of(
			Config.CORS_ORIGINS, Strings.create("https://app.example"))).getCorsPolicy();
		assertEquals("https://app.example",
			single.allowedOriginHeader("https://app.example"));
		assertNull(single.allowedOriginHeader("https://other.example"));

		// Backwards compatibility with Javalin allowHost: a bare configured
		// host receives the legacy default HTTPS scheme.
		Config.CorsPolicy bare = new Config(Maps.of(
			Config.CORS_ORIGINS, Strings.create("app.example"))).getCorsPolicy();
		assertEquals("https://app.example",
			bare.allowedOriginHeader("https://app.example"));
		assertNull(bare.allowedOriginHeader("http://app.example"));
	}

	@Test
	public void testCorsPolicyListAndLoopbackSentinel() {
		Config.CorsPolicy policy = new Config(Maps.of(
			Config.CORS_ORIGINS, Vectors.of(
				Strings.create("https://app.example"),
				Strings.create("loopback")))).getCorsPolicy();

		assertEquals("https://app.example",
			policy.allowedOriginHeader("https://app.example"));
		assertEquals("http://localhost:3000",
			policy.allowedOriginHeader("http://localhost:3000"));
		assertEquals("https://127.0.0.1:9443",
			policy.allowedOriginHeader("https://127.0.0.1:9443"));
		assertEquals("http://[::1]:8080",
			policy.allowedOriginHeader("http://[::1]:8080"));
		assertNull(policy.allowedOriginHeader("http://localhost.evil:3000"));
		assertNull(policy.allowedOriginHeader("http://127.0.0.2:3000"));
	}

	@Test
	public void testCorsPolicyCanBeDisabled() {
		for (Object value : new Object[] {CVMBool.FALSE, Strings.create("none"), Vectors.empty()}) {
			Config.CorsPolicy policy = new Config(Maps.of(Config.CORS_ORIGINS, value))
				.getCorsPolicy();
			assertFalse(policy.enabled());
			assertNull(policy.allowedOriginHeader("https://app.example"));
		}
	}

	@Test
	public void testCorsPolicyRejectsAmbiguousOrMalformedConfig() {
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.CORS_ORIGINS, Vectors.of(Strings.create("none"),
				Strings.create("https://app.example")))).getCorsPolicy());
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.CORS_ORIGINS, Strings.create("https://app.example/path"))).getCorsPolicy());
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.CORS_ORIGINS, CVMBool.TRUE)).getCorsPolicy());
	}
}
