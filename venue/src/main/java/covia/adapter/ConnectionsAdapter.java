package covia.adapter;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnsupportedException;
import covia.grid.Asset;
import covia.venue.RequestContext;
import covia.venue.User;

/**
 * Catalog of service connections available to agents.
 *
 * <p>A connection is an ordinary immutable skill asset with a small
 * {@code connection} facet describing its endpoint and credential references.
 * The skill owns the instructions and tool refs; this adapter owns those skills
 * and derives its read-only discovery/status results from the materialised
 * lattice entries. There is deliberately no second provider registry and no
 * connection state store.</p>
 *
 * <p>Transport and authority stay with their existing owners: HTTP executes
 * requests, the oauth adapter owns connected accounts, and the user's
 * {@code s/} namespace owns the credentials a user supplies. Status checks
 * only whether a named secret or connection exists; it never resolves or
 * decrypts one.</p>
 *
 * <p>A provider served from the user's own site (Jira Cloud, for example)
 * names a {@code siteRecord} in its facet: a path in the caller's workspace
 * holding {@code {baseUrl}}. The site is ordinary user data, not a credential,
 * so status answers it only as an address of that service: one that fills the
 * placeholder in the facet's {@code baseUrl} with a single name, or one of the
 * facet's {@code sites}. A skill calls the address status answers and no
 * other, and a connection with none is not configured.</p>
 */
public class ConnectionsAdapter extends AAdapter {

	private static final AString K_CONNECTION = Strings.intern("connection");
	private static final AString K_CONNECTIONS = Strings.intern("connections");
	private static final AString K_PROVIDERS = Strings.intern("providers");
	private static final AString K_SKILL = Strings.intern("skill");
	private static final AString K_AVAILABLE = Strings.intern("available");
	private static final AString K_CONFIGURED = Strings.intern("configured");
	private static final AString K_CREDENTIALS = Strings.intern("credentials");
	private static final AString K_AUTH = Strings.intern("auth");
	private static final AString K_ALTERNATIVES = Strings.intern("alternatives");

	/** Stable presentation order. Provider metadata itself lives in each skill asset. */
	private static final List<Provider> PROVIDERS = List.of(
		new Provider("airtable"),
		new Provider("asana"),
		new Provider("calendly"),
		new Provider("clickup"),
		new Provider("cloudflare"),
		new Provider("confluence"),
		new Provider("datadog"),
		new Provider("discord"),
		new Provider("github"),
		new Provider("gitlab"),
		new Provider("hubspot"),
		new Provider("intercom"),
		new Provider("jira"),
		new Provider("linear"),
		new Provider("monday"),
		new Provider("notion"),
		new Provider("pagerduty"),
		new Provider("sendgrid"),
		new Provider("sentry"),
		new Provider("shopify"),
		new Provider("slack"),
		new Provider("stripe"),
		new Provider("telegram"),
		new Provider("trello"),
		new Provider("twilio"),
		new Provider("vercel"),
		new Provider("zendesk"));

	private record Provider(String name) {
		String skillRef() {
			return "v/skills/connections/" + name;
		}
	}

	private record ToolState(boolean available, AVector<ACell> unavailable) {}

	private record CredentialPresence(boolean configured, String source) {
		static CredentialPresence missing() {
			return new CredentialPresence(false, null);
		}
	}

	// A provider served from the user's own site: the facet's siteRecord and the record's baseUrl.
	private static final AString K_BASE_URL = Strings.intern("baseUrl");
	private static final AString K_SITE_RECORD = Strings.intern("siteRecord");
	private static final AString K_SITE = Strings.intern("site");
	private static final AString K_SITES = Strings.intern("sites");
	private static final AString K_RECORD = Strings.intern("record");

	/**
	 * The origin of a base URL whose first host label the user supplies, such as
	 * {@code https://<your-site>.atlassian.net}: what precedes the placeholder,
	 * and the service's domain after it.
	 */
	private static final Pattern SITE_TEMPLATE = Pattern.compile("(https://)<[^<>]+>(\\.[a-z0-9.-]+)(?:/.*)?");

	/** A single host label: what may stand in place of the placeholder. */
	private static final Pattern SITE_NAME = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");

	/** Why status answers no site; each is followed by the forms an address may take. */
	static final String NO_SITE = "The site record holds no baseUrl. It must be ";
	static final String NOT_A_SITE = "The site record's baseUrl is not an address of this service. It must be ";
	static final String UNREADABLE_SITE = "The site record cannot be read: ";

	/** The address a site-based connection's calls go to, or, when there is none, why. */
	private record Site(boolean recorded, AString baseUrl, String reason) {}

	@Override
	public String getName() {
		return "connections";
	}

	@Override
	public String getDescription() {
		return "Service connection catalog for agents: owns provider skills and reports their "
			+ "live transport availability and caller-scoped credential presence without exposing "
			+ "secret values. HTTP remains the transport, OAuth owns grants, and s/ owns credentials.";
	}

	@Override
	protected void installAssets() {
		installAsset("connections/list", "/adapters/connections/list.json");
		installAsset("connections/status", "/adapters/connections/status.json");

		// One entry point is visible directly; the mirror also makes connections
		// discoverable after loading the broader auth family. Both are the same asset.
		installSkill("root/connections", "/skills/connections.json");
		installSkill("auth/connections", "/skills/connections.json");
		for (Provider provider : PROVIDERS) {
			installSkill("connections/" + provider.name(), "/skills/" + provider.name() + ".json");
		}
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx,
			AMap<AString, ACell> meta, ACell input) {
		try {
			return switch (getSubOperation(meta)) {
				case "list" -> CompletableFuture.completedFuture(handleList(ctx));
				case "status" -> CompletableFuture.completedFuture(handleStatus(ctx, input));
				default -> CompletableFuture.failedFuture(new UnsupportedException(
					"Unknown connections operation: " + getSubOperation(meta)));
			};
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	/** Immutable provider descriptions plus current transport liveness. */
	private ACell handleList(RequestContext ctx) {
		AVector<ACell> out = Vectors.empty();
		for (Provider provider : PROVIDERS) {
			AMap<AString, ACell> skill = providerSkill(provider, ctx);
			out = out.conj(describe(provider, skill, ctx));
		}
		return Maps.of(K_PROVIDERS, out);
	}

	/** Caller-scoped credential presence; no secret value is read or decrypted. */
	private ACell handleStatus(RequestContext ctx, ACell input) {
		AString userDID = requireUser(ctx);
		ACell rawProvider = RT.getIn(input, Fields.PROVIDER);
		AString only = RT.ensureString(rawProvider);
		if (rawProvider != null && (only == null || only.isEmpty())) {
			throw new InvalidInputException("provider must be a non-empty string");
		}

		Provider selected = (only != null) ? provider(only.toString()) : null;
		AVector<ACell> out = Vectors.empty();
		for (Provider provider : PROVIDERS) {
			if (selected != null && provider != selected) continue;
			AMap<AString, ACell> skill = providerSkill(provider, ctx);
			out = out.conj(status(provider, skill, userDID, ctx));
		}
		return Maps.of(K_CONNECTIONS, out);
	}

	private Provider provider(String name) {
		for (Provider provider : PROVIDERS) {
			if (provider.name().equals(name)) return provider;
		}
		throw new NotFoundException("Unknown connection provider '" + name
			+ "'; available: " + PROVIDERS.stream().map(Provider::name).toList(), name);
	}

	private static AString requireUser(RequestContext ctx) {
		if (ctx == null || ctx.isAnonymous() || ctx.getUserDID() == null) {
			throw new AuthException(
				"connections:status needs an authenticated caller — connection status belongs to a venue user");
		}
		return ctx.getUserDID();
	}

	@SuppressWarnings("unchecked")
	private AMap<AString, ACell> providerSkill(Provider provider, RequestContext ctx) {
		ACell value = engine.resolvePath(Strings.create(provider.skillRef()), ctx);
		if (!(value instanceof AMap<?, ?>)) {
			throw new IllegalStateException("Connection skill is not materialised: " + provider.skillRef());
		}
		AMap<AString, ACell> skill = (AMap<AString, ACell>) value;
		if (!(skill.get(K_CONNECTION) instanceof AMap<?, ?>)) {
			throw new IllegalStateException("Connection skill has no connection facet: " + provider.skillRef());
		}
		return skill;
	}

	@SuppressWarnings("unchecked")
	private AMap<AString, ACell> describe(Provider provider,
			AMap<AString, ACell> skill, RequestContext ctx) {
		AString description = RT.ensureString(skill.get(Fields.DESCRIPTION));
		AMap<AString, ACell> connection = (AMap<AString, ACell>) skill.get(K_CONNECTION);
		AVector<ACell> tools = requireTools(provider, skill);
		ToolState state = toolState(tools, ctx);
		return Maps.of(
			Fields.PROVIDER, Strings.create(provider.name()),
			Fields.DESCRIPTION, description,
			K_SKILL, Strings.create(provider.skillRef()),
			K_CONNECTION, connection,
			Fields.TOOLS, tools,
			K_AVAILABLE, CVMBool.create(state.available()),
			Fields.UNAVAILABLE_TOOLS, state.unavailable());
	}

	@SuppressWarnings("unchecked")
	private ACell status(Provider provider, AMap<AString, ACell> skill,
			AString userDID, RequestContext ctx) {
		AMap<AString, ACell> connection = (AMap<AString, ACell>) skill.get(K_CONNECTION);
		AVector<ACell> alternatives = RT.ensureVector(RT.getIn(connection, K_AUTH, K_ALTERNATIVES));
		if (alternatives == null || alternatives.isEmpty()) {
			throw new IllegalStateException("Connection skill has no auth alternatives: " + provider.skillRef());
		}

		boolean configured = false;
		AVector<ACell> credentials = Vectors.empty();
		for (long i = 0; i < alternatives.count(); i++) {
			AString ref = RT.ensureString(alternatives.get(i));
			if (ref == null || ref.isEmpty()) {
				throw new IllegalStateException("Connection auth alternatives must be non-empty refs: "
					+ provider.skillRef());
			}
			CredentialPresence presence = credentialPresence(userDID, ref.toString());
			configured |= presence.configured();
			AMap<AString, ACell> credential = Maps.of(
				Fields.REF, ref,
				K_CONFIGURED, CVMBool.create(presence.configured()));
			if (presence.source() != null) {
				credential = credential.assoc(Fields.SOURCE, Strings.create(presence.source()));
			}
			credentials = credentials.conj(credential);
		}

		AMap<AString, ACell> site = null;
		AString siteRecord = RT.ensureString(connection.get(K_SITE_RECORD));
		if (siteRecord != null) {
			Site found = site(provider, connection, siteRecord, ctx);
			site = Maps.of(K_RECORD, siteRecord, K_CONFIGURED, CVMBool.create(found.recorded()));
			if (found.baseUrl() != null) site = site.assoc(K_BASE_URL, found.baseUrl());
			if (found.reason() != null) site = site.assoc(Fields.REASON, Strings.create(found.reason()));
			configured &= (found.baseUrl() != null);
		}

		AVector<ACell> tools = requireTools(provider, skill);
		ToolState toolState = toolState(tools, ctx);
		AMap<AString, ACell> out = Maps.of(
			Fields.PROVIDER, Strings.create(provider.name()),
			K_SKILL, Strings.create(provider.skillRef()),
			K_CONFIGURED, CVMBool.create(configured),
			K_CREDENTIALS, credentials,
			K_AVAILABLE, CVMBool.create(toolState.available()),
			Fields.UNAVAILABLE_TOOLS, toolState.unavailable());
		return (site != null) ? out.assoc(K_SITE, site) : out;
	}

	/**
	 * The site the caller's record names, read as the caller like any other
	 * read of their workspace. Without one, a facet whose own base URL is a
	 * real address (a default site) applies.
	 */
	private Site site(Provider provider, AMap<AString, ACell> connection, AString record, RequestContext ctx) {
		AString facetUrl = RT.ensureString(connection.get(K_BASE_URL));
		AMap<AString, ACell> sites = RT.ensureMap(connection.get(K_SITES));
		Matcher template = SITE_TEMPLATE.matcher(String.valueOf(facetUrl));
		if (sites == null && !template.matches()) {
			throw new IllegalStateException("Connection skill names a siteRecord but neither sites nor a "
				+ "placeholder in its baseUrl: " + provider.skillRef());
		}

		ACell value;
		try {
			value = engine.resolvePath(record, ctx);
		} catch (AuthException e) {
			return new Site(false, null, UNREADABLE_SITE + e.getMessage());
		}
		AString recorded = (value instanceof AMap<?, ?> map) ? RT.ensureString(map.get(K_BASE_URL)) : null;
		if (recorded == null || recorded.isEmpty()) {
			return (sites != null) ? new Site(false, facetUrl, null)
				: new Site(false, null, NO_SITE + siteForms(sites, template));
		}
		boolean valid = (sites != null) ? sites.values().contains(recorded) : fills(template, recorded.toString());
		return valid ? new Site(true, recorded, null)
			: new Site(false, null, NOT_A_SITE + siteForms(sites, template));
	}

	/** Whether {@code address} is the template's origin with one name, and nothing else, in place of the placeholder. */
	private static boolean fills(Matcher template, String address) {
		String before = template.group(1);
		String after = template.group(2);
		return address.length() > before.length() + after.length()
			&& address.startsWith(before) && address.endsWith(after)
			&& SITE_NAME.matcher(address.substring(before.length(), address.length() - after.length())).matches();
	}

	/** The addresses a site record may hold, for a refusal. */
	private static String siteForms(AMap<AString, ACell> sites, Matcher template) {
		if (sites == null) return template.group(1) + "<name>" + template.group(2) + ", in lower case with nothing after it";
		StringBuilder sb = new StringBuilder("one of ");
		for (long i = 0; i < sites.count(); i++) {
			if (i > 0) sb.append(", ");
			sb.append(sites.entryAt(i).getValue()).append(" (").append(sites.entryAt(i).getKey()).append(')');
		}
		return sb.toString();
	}

	private AVector<ACell> requireTools(Provider provider, AMap<AString, ACell> skill) {
		AVector<ACell> tools = RT.ensureVector(RT.getIn(skill, K_SKILL, Fields.TOOLS));
		if (tools == null || tools.isEmpty()) {
			throw new IllegalStateException("Connection skill has no tools: " + provider.skillRef());
		}
		return tools;
	}

	/** Liveness is a venue fact, distinct from the caller's capability to invoke the tool. */
	private ToolState toolState(AVector<ACell> tools, RequestContext ctx) {
		AVector<ACell> unavailable = Vectors.empty();
		for (long i = 0; i < tools.count(); i++) {
			AString op = RT.ensureString(tools.get(i));
			String reason = null;
			if (op == null) {
				reason = "tool ref is not a string";
			} else {
				Asset asset = engine.resolveAsset(op, ctx);
				if (asset == null) {
					reason = "operation does not resolve";
				} else {
					String adapter = AAdapter.getAdapterName(asset.meta());
					if (adapter == null) reason = "operation has no dispatch adapter";
					else if (!engine.hasAdapter(adapter)) reason = "adapter '" + adapter + "' is disabled or unavailable";
				}
			}
			if (reason != null) {
				unavailable = unavailable.conj(Maps.of(
					Fields.OPERATION, op != null ? op : tools.get(i),
					Fields.REASON, Strings.create(reason)));
			}
		}
		return new ToolState(unavailable.isEmpty(), unavailable);
	}

	private CredentialPresence credentialPresence(AString userDID, String ref) {
		// A connected account is the oauth adapter's to report, by presence only.
		if (ref.startsWith(TokenSource.PREFIX)) {
			TokenSource source = engine.findAdapter(TokenSource.class);
			return (source != null && source.connected(userDID, ref.substring(TokenSource.PREFIX.length())))
				? new CredentialPresence(true, "oauth") : CredentialPresence.missing();
		}
		String name = secretName(ref);
		if (name == null) return CredentialPresence.missing();

		// A credential reference resolves in the caller's own store only.
		User user = engine.getVenueState().users().user(userDID);
		return (user != null && user.secrets().exists(name))
			? new CredentialPresence(true, "user") : CredentialPresence.missing();
	}

	/** The secret-record name corresponding to an HTTP credential ref. */
	private static String secretName(String ref) {
		if (ref.startsWith("/s/")) return nonEmpty(ref.substring(3));
		if (ref.startsWith("s/")) return nonEmpty(ref.substring(2));
		return null;
	}

	private static String nonEmpty(String value) {
		return value.isEmpty() ? null : value;
	}
}
