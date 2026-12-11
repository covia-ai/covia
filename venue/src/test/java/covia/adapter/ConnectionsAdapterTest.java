package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.adapter.agent.Skills;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.SecretStore;
import covia.venue.TestEngine;

/** Connection catalog, status secrecy, and standard skill integration. */
public class ConnectionsAdapterTest {

	private final Engine engine = TestEngine.ENGINE;
	private AString userDID;
	private RequestContext ctx;

	@BeforeEach
	public void setup(TestInfo info) {
		userDID = TestEngine.uniqueDID(info);
		ctx = RequestContext.of(userDID);
	}

	private ACell invoke(String op, AMap<AString, ACell> input) throws Exception {
		return engine.jobs().invokeInternal(op, input, ctx).get(10, TimeUnit.SECONDS);
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> named(ACell result, String vectorKey, String provider) {
		AVector<ACell> values = RT.ensureVector(RT.getIn(result, vectorKey));
		assertNotNull(values, result.toString());
		for (long i = 0; i < values.count(); i++) {
			AMap<AString, ACell> value = (AMap<AString, ACell>) values.get(i);
			if (Strings.create(provider).equals(value.get(Strings.intern("provider")))) return value;
		}
		throw new AssertionError("No provider " + provider + " in " + result);
	}

	@Test
	public void testListIsDerivedFromProviderSkills() throws Exception {
		ACell result = invoke("v/ops/connections/list", Maps.empty());
		AVector<ACell> providers = RT.ensureVector(RT.getIn(result, "providers"));
		assertEquals(27, providers.count());
		assertEquals(Strings.create("airtable"), RT.getIn(providers.get(0), "provider"));
		assertEquals(Strings.create("calendly"), RT.getIn(providers.get(2), "provider"));
		assertEquals(Strings.create("cloudflare"), RT.getIn(providers.get(4), "provider"));
		assertEquals(Strings.create("datadog"), RT.getIn(providers.get(6), "provider"));
		assertEquals(Strings.create("gitlab"), RT.getIn(providers.get(9), "provider"));
		assertEquals(Strings.create("notion"), RT.getIn(providers.get(15), "provider"));
		assertEquals(Strings.create("slack"), RT.getIn(providers.get(20), "provider"));
		assertEquals(Strings.create("twilio"), RT.getIn(providers.get(24), "provider"));
		assertEquals(Strings.create("zendesk"), RT.getIn(providers.get(26), "provider"));

		AMap<AString, ACell> notion = named(result, "providers", "notion");
		assertEquals(Strings.create("v/skills/connections/notion"), notion.get(Strings.intern("skill")));
		assertEquals(Strings.create("https://api.notion.com/v1"), RT.getIn(notion, "connection", "baseUrl"));
		assertEquals(Strings.create("s/NOTION_TOKEN"), RT.getIn(notion, "connection", "auth", "alternatives", 0L));
		assertEquals(CVMBool.TRUE, notion.get(Strings.intern("available")));
		assertTrue(RT.ensureVector(notion.get(Strings.intern("unavailableTools"))).isEmpty());
		assertTrue(RT.ensureVector(notion.get(Strings.intern("tools"))).contains(
			Strings.create("v/ops/connections/status")));
	}

	@Test
	public void testStatusChecksPresenceWithoutReturningSecret() throws Exception {
		ACell before = invoke("v/ops/connections/status", Maps.of("provider", "notion"));
		assertEquals(CVMBool.FALSE, named(before, "connections", "notion").get(Strings.intern("configured")));

		String plaintext = "never-return-this-notion-value";
		engine.getVenueState().users().ensure(userDID).secrets().store(
			"NOTION_TOKEN", plaintext, SecretStore.keys(engine.getKeyPair()));

		ACell after = invoke("v/ops/connections/status", Maps.of("provider", "notion"));
		AMap<AString, ACell> notion = named(after, "connections", "notion");
		assertEquals(CVMBool.TRUE, notion.get(Strings.intern("configured")));
		assertEquals(Strings.create("s/NOTION_TOKEN"), RT.getIn(notion, "credentials", 0L, "ref"));
		assertEquals(CVMBool.TRUE, RT.getIn(notion, "credentials", 0L, "configured"));
		assertEquals(Strings.create("user"), RT.getIn(notion, "credentials", 0L, "source"));
		assertFalse(after.toString().contains(plaintext), "status must never materialise a secret value");
	}

	@Test
	public void testDatadogDescribesItsSites() throws Exception {
		AMap<AString, ACell> datadog = named(invoke("v/ops/connections/list", Maps.empty()), "providers", "datadog");
		assertEquals(Strings.create("https://api.datadoghq.com"), RT.getIn(datadog, "connection", "baseUrl"));
		assertEquals(Strings.create("secret-header"), RT.getIn(datadog, "connection", "auth", "kind"));
		assertEquals(Strings.create("s/DATADOG_API_KEY"), RT.getIn(datadog, "connection", "auth", "alternatives", 0L));
		assertEquals(Strings.create("w/connections/datadog"), RT.getIn(datadog, "connection", "siteRecord"));
		assertEquals(CVMBool.TRUE, datadog.get(Strings.intern("available")));

		String[][] sites = {
			{"US1", "https://api.datadoghq.com"},
			{"US3", "https://api.us3.datadoghq.com"},
			{"US5", "https://api.us5.datadoghq.com"},
			{"EU1", "https://api.datadoghq.eu"},
			{"AP1", "https://api.ap1.datadoghq.com"},
			{"US1-FED", "https://api.ddog-gov.com"},
		};
		AMap<AString, ACell> declared = RT.ensureMap(RT.getIn(datadog, "connection", "sites"));
		assertEquals(sites.length, declared.count());
		for (String[] site : sites) {
			assertEquals(Strings.create(site[1]), declared.get(Strings.create(site[0])), site[0]);
		}
		assertEquals(declared.get(Strings.create("US1")), RT.getIn(datadog, "connection", "baseUrl"),
			"the facet's base URL is the US1 site");

		Skills.ResolvedSkill skill = Skills.resolveRef(engine, ctx, Strings.create("v/skills/connections/datadog"));
		assertTrue(skill.toolOps().contains(Strings.create("v/ops/http/get")));
		assertTrue(skill.toolOps().contains(Strings.create("v/ops/covia/read")));
		assertFalse(skill.toolOps().contains(Strings.create("v/ops/covia/write")), "only the user sets the site");
	}

	@Test
	public void testDatadogStatusChecksTheApiKey() throws Exception {
		AMap<AString, ACell> before = named(
			invoke("v/ops/connections/status", Maps.of("provider", "datadog")), "connections", "datadog");
		assertEquals(CVMBool.FALSE, before.get(Strings.intern("configured")));

		engine.getVenueState().users().ensure(userDID).secrets().store(
			"DATADOG_API_KEY", "never-return-datadog", SecretStore.keys(engine.getKeyPair()));
		ACell after = invoke("v/ops/connections/status", Maps.of("provider", "datadog"));
		AMap<AString, ACell> datadog = named(after, "connections", "datadog");
		assertEquals(Strings.create("s/DATADOG_API_KEY"), RT.getIn(datadog, "credentials", 0L, "ref"));
		assertEquals(CVMBool.TRUE, datadog.get(Strings.intern("configured")),
			"US1 applies without a site record, so the key configures it");
		assertFalse(after.toString().contains("never-return-datadog"));
	}

	@Test
	public void testSlackCredentialRefsAreAlternatives() throws Exception {
		engine.getVenueState().users().ensure(userDID).secrets().store(
			"SLACK_USER_TOKEN", "xoxp-never-return", SecretStore.keys(engine.getKeyPair()));
		ACell result = invoke("v/ops/connections/status", Maps.of("provider", "slack"));
		AMap<AString, ACell> slack = named(result, "connections", "slack");
		assertEquals(CVMBool.TRUE, slack.get(Strings.intern("configured")),
			"either documented Slack token configures the connection");
		AVector<ACell> credentials = RT.ensureVector(slack.get(Strings.intern("credentials")));
		assertEquals(2, credentials.count());
		assertEquals(CVMBool.FALSE, RT.getIn(credentials.get(0), "configured"));
		assertEquals(CVMBool.TRUE, RT.getIn(credentials.get(1), "configured"));
	}

	/** provider, baseUrl, auth kind, credential ref, siteRecord (null when the base URL is fixed). */
	private static final String[][] PLATFORMS = {
		{"cloudflare", "https://api.cloudflare.com/client/v4", "bearer-secret", "s/CLOUDFLARE_API_TOKEN", null},
		{"vercel", "https://api.vercel.com", "bearer-secret", "s/VERCEL_TOKEN", null},
		{"trello", "https://api.trello.com/1", "secret-header", "s/TRELLO_AUTH", null},
		{"confluence", "https://<your-site>.atlassian.net/wiki", "secret-header", "s/CONFLUENCE_AUTH", "w/connections/confluence"},
		{"zendesk", "https://<your-site>.zendesk.com/api/v2", "secret-header", "s/ZENDESK_AUTH", "w/connections/zendesk"},
		{"shopify", "https://<your-shop>.myshopify.com/admin/api/2024-10", "secret-header", "s/SHOPIFY_TOKEN", "w/connections/shopify"},
	};

	@Test
	public void testPlatformProvidersDescribeTheirConnections() throws Exception {
		ACell result = invoke("v/ops/connections/list", Maps.empty());
		for (String[] p : PLATFORMS) {
			AMap<AString, ACell> listed = named(result, "providers", p[0]);
			assertEquals(Strings.create("v/skills/connections/" + p[0]), listed.get(Strings.intern("skill")));
			assertEquals(Strings.create(p[1]), RT.getIn(listed, "connection", "baseUrl"), p[0]);
			assertEquals(Strings.create(p[2]), RT.getIn(listed, "connection", "auth", "kind"), p[0]);
			AVector<ACell> alternatives = RT.ensureVector(RT.getIn(listed, "connection", "auth", "alternatives"));
			assertEquals(1, alternatives.count(), p[0]);
			assertEquals(Strings.create(p[3]), alternatives.get(0), p[0]);
			assertEquals(p[4] == null ? null : Strings.create(p[4]), RT.getIn(listed, "connection", "siteRecord"), p[0]);
			assertEquals(CVMBool.TRUE, listed.get(Strings.intern("available")), p[0]);

			Skills.ResolvedSkill skill = Skills.resolveRef(
				engine, ctx, Strings.create("v/skills/connections/" + p[0]));
			assertTrue(skill.toolOps().contains(Strings.create("v/ops/http/get")), p[0]);
			assertTrue(skill.toolOps().contains(Strings.create("v/ops/connections/status")), p[0]);
			assertEquals(p[4] != null, skill.toolOps().contains(Strings.create("v/ops/covia/read")),
				p[0] + ": a site-based skill reads the user's site record");
			assertFalse(skill.toolOps().contains(Strings.create("v/ops/covia/write")),
				p[0] + ": only the user sets the site");
		}
	}

	@Test
	public void testPlatformStatusFollowsTheNamedCredential() throws Exception {
		for (String[] p : PLATFORMS) {
			AMap<AString, ACell> before = named(
				invoke("v/ops/connections/status", Maps.of("provider", p[0])), "connections", p[0]);
			assertEquals(CVMBool.FALSE, RT.getIn(before, "credentials", 0L, "configured"), p[0]);

			String plaintext = "never-return-" + p[0];
			engine.getVenueState().users().ensure(userDID).secrets().store(
				p[3].substring(2), plaintext, SecretStore.keys(engine.getKeyPair()));
			ACell after = invoke("v/ops/connections/status", Maps.of("provider", p[0]));
			AMap<AString, ACell> entry = named(after, "connections", p[0]);
			assertEquals(Strings.create(p[3]), RT.getIn(entry, "credentials", 0L, "ref"), p[0]);
			assertEquals(CVMBool.TRUE, RT.getIn(entry, "credentials", 0L, "configured"), p[0]);
			assertFalse(after.toString().contains(plaintext), p[0]);
		}
	}

	@Test
	public void testUnknownProviderAndAnonymousStatusFail() {
		assertThrows(ExecutionException.class,
			() -> invoke("v/ops/connections/status", Maps.of("provider", "missing")));
		assertThrows(ExecutionException.class, () -> engine.jobs().invokeInternal(
			"v/ops/connections/status", Maps.empty(), RequestContext.ANONYMOUS)
			.get(10, TimeUnit.SECONDS));
	}

	@Test
	public void testConnectionsUseOrdinarySkillSourcesAndTools() {
		Skills.ResolvedSkill entry = Skills.resolveRef(
			engine, ctx, Strings.create("v/skills/root/connections"));
		assertTrue(entry.skillsets().contains(Strings.create("v/skills/connections")));
		assertTrue(entry.toolOps().contains(Strings.create("v/ops/connections/list")));

		Skills.ResolvedSkill notion = Skills.resolveRef(
			engine, ctx, Strings.create("v/skills/connections/notion"));
		assertTrue(notion.toolOps().contains(Strings.create("v/ops/http/get")));
		assertTrue(notion.toolOps().contains(Strings.create("v/ops/connections/status")));
		assertNotNull(RT.getIn(engine.resolvePath(
			Strings.create("v/skills/connections/notion"), ctx), "connection"));
	}

	@Test
	public void testListReportsDisabledTransportWithoutChangingSkills() throws Exception {
		Engine isolated = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true)));
		try {
			Engine.addDemoAssets(isolated);
			assertTrue(isolated.disableAdapter("http"));
			RequestContext isolatedCtx = RequestContext.of(Strings.create("did:test:connections-disabled-http"));
			ACell result = isolated.jobs().invokeInternal(
				"v/ops/connections/list", Maps.empty(), isolatedCtx).get(10, TimeUnit.SECONDS);
			AMap<AString, ACell> notion = named(result, "providers", "notion");
			assertEquals(CVMBool.FALSE, notion.get(Strings.intern("available")));
			assertEquals(2, RT.ensureVector(notion.get(Strings.intern("unavailableTools"))).count());
			assertNotNull(isolated.resolvePath(Strings.create("v/skills/connections/notion"), isolatedCtx),
				"the canonical connection skill remains stable while liveness changes");
		} finally {
			isolated.close();
		}
	}

	@Test
	public void testJiraSiteComesFromTheUsersSiteRecord() throws Exception {
		AMap<AString, ACell> listed = named(invoke("v/ops/connections/list", Maps.empty()), "providers", "jira");
		assertEquals(Strings.create("w/connections/jira"), RT.getIn(listed, "connection", "siteRecord"));
		Skills.ResolvedSkill skill = Skills.resolveRef(engine, ctx, Strings.create("v/skills/connections/jira"));
		assertTrue(skill.toolOps().contains(Strings.create("v/ops/covia/read")), "the skill reads the site record");
		assertFalse(skill.toolOps().contains(Strings.create("v/ops/covia/write")), "only the user sets the site");

		engine.getVenueState().users().ensure(userDID).secrets().store(
			"ATLASSIAN_AUTH", "Basic never-return", SecretStore.keys(engine.getKeyPair()));
		AMap<AString, ACell> noSite = named(
			invoke("v/ops/connections/status", Maps.of("provider", "jira")), "connections", "jira");
		assertEquals(CVMBool.TRUE, RT.getIn(noSite, "credentials", 0L, "configured"));
		assertEquals(Strings.create("w/connections/jira"), RT.getIn(noSite, "site", "record"));
		assertEquals(CVMBool.FALSE, RT.getIn(noSite, "site", "configured"));
		assertEquals(CVMBool.FALSE, noSite.get(Strings.intern("configured")),
			"a credential without the user's site does not configure Jira");

		// The user sets the site; the test writes it as the user would.
		invoke("v/ops/covia/write", Maps.of("path", "w/connections/jira",
			"value", Maps.of("baseUrl", "https://acme.atlassian.net")));
		AMap<AString, ACell> withSite = named(
			invoke("v/ops/connections/status", Maps.of("provider", "jira")), "connections", "jira");
		assertEquals(CVMBool.TRUE, RT.getIn(withSite, "site", "configured"));
		assertEquals(CVMBool.TRUE, withSite.get(Strings.intern("configured")));
	}

	@Test
	public void testSiteRecordAloneDoesNotConfigureJira() throws Exception {
		invoke("v/ops/covia/write", Maps.of("path", "w/connections/jira",
			"value", Maps.of("baseUrl", "https://acme.atlassian.net")));
		AMap<AString, ACell> jira = named(
			invoke("v/ops/connections/status", Maps.of("provider", "jira")), "connections", "jira");
		assertEquals(CVMBool.TRUE, RT.getIn(jira, "site", "configured"));
		assertEquals(CVMBool.FALSE, jira.get(Strings.intern("configured")));
	}

	@Test
	public void testProvidersWithoutSiteRecordReportNoSite() throws Exception {
		AMap<AString, ACell> notion = named(
			invoke("v/ops/connections/status", Maps.of("provider", "notion")), "connections", "notion");
		assertNull(notion.get(Strings.intern("site")));
	}
}
