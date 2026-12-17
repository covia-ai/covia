package covia.adapter.tailscale;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.utils.NearestNames;
import covia.venue.Config;
import covia.venue.RequestContext;

/**
 * The venue host's Tailscale daemon, read through its LocalAPI: the daemon's
 * state, the devices on the tailnet, and who is behind a tailnet address.
 *
 * <p>The adapter assumes {@code tailscaled} runs on the venue's host and asks
 * it afresh on each call, so the daemon may start, stop or log in after the
 * venue does. It never starts the daemon or changes its settings. Answers are
 * reshaped into this adapter's own forms, defined in
 * {@code venue/docs/adapters/TAILSCALE.md}, rather than passed through, since
 * Tailscale makes no promise about its JSON.</p>
 *
 * <p>Every operation is venue-owned and read-only: each requires
 * {@code tailscale/read} on {@code <venue DID>/tailscale}.</p>
 */
public class TailscaleAdapter extends AAdapter {

	static final String RESOURCE = "tailscale";
	/** How long one LocalAPI request may take. */
	static final long TIMEOUT_MS = 10_000;
	/** The longest daemon reply quoted in a failure. */
	static final int MAX_QUOTE = 300;

	static final String STATUS_PATH = "/localapi/v0/status";
	static final String WHOIS_PATH = "/localapi/v0/whois";

	public static final String NOT_REACHABLE =
		"tailscaled is not reachable at %s (is it running, and may this venue's OS user connect to it?): %s";
	public static final String NO_ANSWER = "tailscaled at %s did not answer: %s";
	public static final String REFUSED = "tailscaled at %s refused this venue's request (HTTP %d): %s";
	public static final String DAEMON_ERROR = "tailscaled at %s answered HTTP %d: %s";
	public static final String UNREADABLE = "tailscaled at %s gave an answer this venue cannot read";
	public static final String NO_DEVICE = "No tailnet device has the address %s";
	public static final String BAD_ADDRESS = "tailscaled refused the address %s: %s";
	public static final String ADDRESS_REQUIRED = "address is required: a tailnet IP address, optionally with a port";
	public static final String UNKNOWN_OPERATION = "Unknown tailscale operation: %s";
	/** Refusals of the {@code adapters.tailscale} settings; an unknown one's name is followed by {@link NearestNames#hint}. */
	public static final String UNKNOWN_SETTING = "adapters.tailscale: unknown setting '%s'%s";
	public static final String BAD_SOCKET = "adapters.tailscale.socket must be a non-empty string";

	// Settings and answers
	static final AString K_SOCKET = Strings.intern("socket");
	static final AString K_STATE = Strings.intern("state");
	static final AString K_AUTH_URL = Strings.intern("authURL");
	static final AString K_SELF = Strings.intern("self");
	static final AString K_TAILNET = Strings.intern("tailnet");
	static final AString K_MAGIC_DNS_SUFFIX = Strings.intern("magicDNSSuffix");
	static final AString K_HEALTH = Strings.intern("health");
	static final AString K_PEERS = Strings.intern("peers");
	static final AString K_DNS_NAME = Strings.intern("dnsName");
	static final AString K_ADDRESSES = Strings.intern("addresses");
	static final AString K_OS = Strings.intern("os");
	static final AString K_ONLINE = Strings.intern("online");
	static final AString K_TAGS = Strings.intern("tags");
	static final AString K_USER = Strings.intern("user");
	static final AString K_LOGIN = Strings.intern("login");
	static final AString K_DISPLAY_NAME = Strings.intern("displayName");

	// tailscaled's JSON (ipnstate.Status, apitype.WhoIsResponse)
	private static final AString T_BACKEND_STATE = Strings.intern("BackendState");
	private static final AString T_VERSION = Strings.intern("Version");
	private static final AString T_AUTH_URL = Strings.intern("AuthURL");
	private static final AString T_SELF = Strings.intern("Self");
	private static final AString T_PEER = Strings.intern("Peer");
	private static final AString T_USER = Strings.intern("User");
	private static final AString T_CURRENT_TAILNET = Strings.intern("CurrentTailnet");
	private static final AString T_NAME = Strings.intern("Name");
	private static final AString T_MAGIC_DNS_SUFFIX = Strings.intern("MagicDNSSuffix");
	private static final AString T_HEALTH = Strings.intern("Health");
	private static final AString T_ID = Strings.intern("ID");
	private static final AString T_HOST_NAME = Strings.intern("HostName");
	private static final AString T_DNS_NAME = Strings.intern("DNSName");
	private static final AString T_OS = Strings.intern("OS");
	private static final AString T_USER_ID = Strings.intern("UserID");
	private static final AString T_TAILSCALE_IPS = Strings.intern("TailscaleIPs");
	private static final AString T_TAGS = Strings.intern("Tags");
	private static final AString T_ONLINE = Strings.intern("Online");
	private static final AString T_LOGIN_NAME = Strings.intern("LoginName");
	private static final AString T_DISPLAY_NAME = Strings.intern("DisplayName");
	private static final AString T_NODE = Strings.intern("Node");
	private static final AString T_USER_PROFILE = Strings.intern("UserProfile");
	private static final AString T_STABLE_ID = Strings.intern("StableID");
	private static final AString T_ADDRESSES = Strings.intern("Addresses");
	private static final AString T_HOSTINFO = Strings.intern("Hostinfo");

	private static final Set<AString> SETTINGS = Set.of(Config.ENABLED, K_SOCKET);
	/** {@link #SETTINGS} in name order, for {@link NearestNames}. */
	private static final List<String> SETTING_NAMES = SETTINGS.stream().map(AString::toString).sorted().toList();

	private volatile LocalApi api = new LocalApi(LocalApi.defaultAddress(), TIMEOUT_MS);

	@Override
	public String getName() {
		return "tailscale";
	}

	@Override
	public String getDescription() {
		return "The venue host's Tailscale daemon: its state and this machine's tailnet name and addresses, "
			+ "the devices on the tailnet, and which device and user are behind a tailnet address. "
			+ "Read-only; expects tailscaled to be running on the venue's host. Venue-owned.";
	}

	@Override
	protected void installAssets() {
		installAsset("tailscale/status", "/adapters/tailscale/status.json");
		installAsset("tailscale/peers", "/adapters/tailscale/peers.json");
		installAsset("tailscale/whois", "/adapters/tailscale/whois.json");
	}

	/**
	 * Takes the daemon's socket from {@code adapters.tailscale.socket}, or the
	 * platform's default.
	 *
	 * @throws ConfigurationException for a setting it refuses
	 */
	@Override
	public void configure(AMap<AString, ACell> config, boolean strict) {
		api = new LocalApi(socket(config, strict), TIMEOUT_MS);
	}

	/** Where this adapter reaches the daemon. */
	@Override
	public AMap<AString, ACell> info() {
		return Maps.of(K_SOCKET, Strings.create(api.address()));
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		try {
			String sub = getSubOperation(meta);
			Supplier<ACell> work = switch (sub) {
				case "status" -> this::status;
				case "peers" -> this::peers;
				case "whois" -> () -> whois(input);
				default -> throw new UnsupportedException(UNKNOWN_OPERATION.formatted(sub));
			};
			engine.requireVenueAuthority(ctx, RESOURCE, Abilities.TAILSCALE_READ);
			return CompletableFuture.supplyAsync(work, VIRTUAL_EXECUTOR);
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	// ========== Settings ==========

	/**
	 * The daemon's socket: a Unix domain socket path, or a Windows named pipe
	 * ({@code \\.\pipe\...}).
	 *
	 * @throws ConfigurationException for a setting it refuses
	 */
	static String socket(AMap<AString, ACell> config, boolean strict) {
		if (config == null) config = Maps.empty();
		if (strict) {
			for (long i = 0; i < config.count(); i++) {
				AString key = config.entryAt(i).getKey();
				if (!SETTINGS.contains(key)) {
					throw new ConfigurationException(UNKNOWN_SETTING.formatted(key, NearestNames.hint(key.toString(), SETTING_NAMES)));
				}
			}
		}
		ACell raw = config.get(K_SOCKET);
		if (raw == null) return LocalApi.defaultAddress();
		AString socket = RT.ensureString(raw);
		if (socket == null || socket.count() == 0) throw new ConfigurationException(BAD_SOCKET);
		return socket.toString();
	}

	// ========== Operations ==========

	private ACell status() {
		AMap<AString, ACell> st = query(STATUS_PATH + "?peers=false");
		AMap<AString, ACell> users = map(st.get(T_USER));
		AMap<AString, ACell> out = Maps.empty();
		out = put(out, K_STATE, text(st.get(T_BACKEND_STATE)));
		out = put(out, Fields.VERSION, text(st.get(T_VERSION)));
		out = put(out, K_AUTH_URL, text(st.get(T_AUTH_URL)));
		AMap<AString, ACell> self = map(st.get(T_SELF));
		if (self != null) out = out.assoc(K_SELF, device(self, users));
		AMap<AString, ACell> tailnet = map(st.get(T_CURRENT_TAILNET));
		if (tailnet != null) {
			AMap<AString, ACell> t = Maps.empty();
			t = put(t, Fields.NAME, text(tailnet.get(T_NAME)));
			t = put(t, K_MAGIC_DNS_SUFFIX, text(tailnet.get(T_MAGIC_DNS_SUFFIX)));
			out = out.assoc(K_TAILNET, t);
		}
		AVector<ACell> health = texts(st.get(T_HEALTH));
		if (health.count() > 0) out = out.assoc(K_HEALTH, health);
		return out;
	}

	private ACell peers() {
		AMap<AString, ACell> st = query(STATUS_PATH);
		AMap<AString, ACell> users = map(st.get(T_USER));
		AMap<AString, ACell> peerMap = map(st.get(T_PEER));
		List<AMap<AString, ACell>> list = new ArrayList<>();
		if (peerMap != null) {
			for (long i = 0; i < peerMap.count(); i++) {
				AMap<AString, ACell> peer = map(peerMap.entryAt(i).getValue());
				if (peer != null) list.add(device(peer, users));
			}
		}
		list.sort(Comparator.comparing((AMap<AString, ACell> d) -> String.valueOf(d.get(Fields.NAME)))
			.thenComparing(d -> String.valueOf(d.get(K_DNS_NAME))));
		return Maps.of(K_PEERS, Vectors.create(list));
	}

	private ACell whois(ACell input) {
		AString address = RT.ensureString(RT.getIn(input, Fields.ADDRESS));
		if (address == null || address.count() == 0) throw new InvalidInputException(ADDRESS_REQUIRED);
		LocalApi a = api;
		LocalApi.Response r = exchange(a, WHOIS_PATH + "?addr=" + URLEncoder.encode(address.toString(), StandardCharsets.UTF_8));
		if (r.status() == 404) throw new NotFoundException(NO_DEVICE.formatted(address), address.toString());
		if (r.status() == 400) throw new InvalidInputException(BAD_ADDRESS.formatted(address, quote(r)));
		AMap<AString, ACell> who = parse(a, r);
		AMap<AString, ACell> node = map(who.get(T_NODE));
		if (node == null) throw new UnavailableException(UNREADABLE.formatted(a.address()));
		AMap<AString, ACell> d = Maps.empty();
		d = put(d, Fields.ID, text(node.get(T_STABLE_ID)));
		AString dns = dnsName(text(node.get(T_NAME)));
		d = put(d, Fields.NAME, firstLabel(dns));
		d = put(d, K_DNS_NAME, dns);
		d = d.assoc(K_ADDRESSES, hostAddresses(node.get(T_ADDRESSES)));
		AMap<AString, ACell> hostinfo = map(node.get(T_HOSTINFO));
		if (hostinfo != null) d = put(d, K_OS, text(hostinfo.get(T_OS)));
		ACell online = node.get(T_ONLINE);
		if (online instanceof CVMBool) d = d.assoc(K_ONLINE, online);
		return owner(d, node.get(T_TAGS), map(who.get(T_USER_PROFILE)));
	}

	// ========== Shapes ==========

	/** A device as {@code status} and {@code peers} give it, from tailscaled's PeerStatus. */
	private static AMap<AString, ACell> device(AMap<AString, ACell> ps, AMap<AString, ACell> users) {
		AMap<AString, ACell> d = Maps.empty();
		d = put(d, Fields.ID, text(ps.get(T_ID)));
		AString dns = dnsName(text(ps.get(T_DNS_NAME)));
		d = put(d, Fields.NAME, (dns != null) ? firstLabel(dns) : text(ps.get(T_HOST_NAME)));
		d = put(d, K_DNS_NAME, dns);
		d = d.assoc(K_ADDRESSES, texts(ps.get(T_TAILSCALE_IPS)));
		d = put(d, K_OS, text(ps.get(T_OS)));
		d = d.assoc(K_ONLINE, CVMBool.create(CVMBool.TRUE.equals(ps.get(T_ONLINE))));
		AMap<AString, ACell> profile = null;
		ACell userId = ps.get(T_USER_ID);
		if (users != null && userId != null) profile = map(users.get(Strings.create(RT.str(userId).toString())));
		return owner(d, ps.get(T_TAGS), profile);
	}

	/** A tagged device lists its tags; any other lists the user who owns it. */
	private static AMap<AString, ACell> owner(AMap<AString, ACell> d, ACell rawTags, AMap<AString, ACell> profile) {
		AVector<ACell> tags = texts(rawTags);
		if (tags.count() > 0) return d.assoc(K_TAGS, tags);
		if (profile == null) return d;
		AMap<AString, ACell> user = Maps.empty();
		user = put(user, K_LOGIN, text(profile.get(T_LOGIN_NAME)));
		user = put(user, K_DISPLAY_NAME, text(profile.get(T_DISPLAY_NAME)));
		return user.count() == 0 ? d : d.assoc(K_USER, user);
	}

	/** A MagicDNS name without its trailing dot, or null for none. */
	private static AString dnsName(AString fqdn) {
		if (fqdn == null) return null;
		String s = fqdn.toString();
		if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
		return s.isEmpty() ? null : Strings.create(s);
	}

	private static AString firstLabel(AString dns) {
		if (dns == null) return null;
		String s = dns.toString();
		int dot = s.indexOf('.');
		return (dot < 0) ? dns : Strings.create(s.substring(0, dot));
	}

	/** A node's addresses, which tailscaled gives as host prefixes such as {@code 100.64.0.1/32}. */
	private static AVector<ACell> hostAddresses(ACell prefixes) {
		AVector<ACell> in = texts(prefixes);
		List<ACell> out = new ArrayList<>();
		for (long i = 0; i < in.count(); i++) {
			String p = in.get(i).toString();
			int slash = p.indexOf('/');
			out.add(Strings.create(slash < 0 ? p : p.substring(0, slash)));
		}
		return Vectors.create(out);
	}

	// ========== LocalAPI ==========

	/** GETs a LocalAPI target that answers a JSON object. */
	private AMap<AString, ACell> query(String target) {
		LocalApi a = api;
		return parse(a, exchange(a, target));
	}

	private static LocalApi.Response exchange(LocalApi a, String target) {
		LocalApi.Response r;
		try {
			r = a.get(target);
		} catch (LocalApi.NotReachable e) {
			throw new UnavailableException(NOT_REACHABLE.formatted(a.address(), e.getMessage()), e);
		} catch (IOException e) {
			throw new UnavailableException(NO_ANSWER.formatted(a.address(), e.getMessage()), e);
		}
		return r;
	}

	/** The JSON object of a successful answer. */
	private static AMap<AString, ACell> parse(LocalApi a, LocalApi.Response r) {
		int status = r.status();
		if (status == 401 || status == 403) throw new UnavailableException(REFUSED.formatted(a.address(), status, quote(r)));
		if (status < 200 || status > 299) throw new UnavailableException(DAEMON_ERROR.formatted(a.address(), status, quote(r)));
		ACell parsed;
		try {
			parsed = JSON.parse(r.text());
		} catch (RuntimeException e) {
			throw new UnavailableException(UNREADABLE.formatted(a.address()), e);
		}
		AMap<AString, ACell> m = map(parsed);
		if (m == null) throw new UnavailableException(UNREADABLE.formatted(a.address()));
		return m;
	}

	/** A daemon reply, trimmed and shortened for a failure message. */
	private static String quote(LocalApi.Response r) {
		String s = r.text().strip();
		return s.length() <= MAX_QUOTE ? s : s.substring(0, MAX_QUOTE) + "...";
	}

	// ========== JSON helpers ==========

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> map(ACell v) {
		return (v instanceof AMap) ? (AMap<AString, ACell>) v : null;
	}

	/** A non-empty string, or null. */
	private static AString text(ACell v) {
		return (v instanceof AString s && s.count() > 0) ? s : null;
	}

	/** The non-empty strings of a JSON array; empty for anything else. */
	private static AVector<ACell> texts(ACell v) {
		AVector<ACell> in = RT.ensureVector(v);
		if (in == null) return Vectors.empty();
		List<ACell> out = new ArrayList<>();
		for (long i = 0; i < in.count(); i++) {
			AString s = text(in.get(i));
			if (s != null) out.add(s);
		}
		return Vectors.create(out);
	}

	private static AMap<AString, ACell> put(AMap<AString, ACell> m, AString key, ACell value) {
		return (value == null) ? m : m.assoc(key, value);
	}
}
