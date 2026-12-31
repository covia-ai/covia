package covia.adapter;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import convex.api.Convex;
import convex.auth.did.DIDKeyAuthorizer;
import convex.auth.ucan.UCAN;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.MemoryStore;
import convex.lattice.cursor.Cursors;
import convex.node.LatticeConnectionManager;
import convex.node.LatticePropagator;
import convex.node.LatticePropagatorConfig;
import convex.node.NodeConfig;
import convex.p2p.P2PLattice;
import convex.p2p.P2PNode;
import convex.p2p.P2PUser;
import convex.p2p.SocialDirectory;
import convex.social.PublicRooms;
import convex.social.Social;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Principals;
import covia.utils.SettingPaths;
import covia.venue.AdapterState;
import covia.venue.Config;
import covia.venue.RequestContext;

/**
 * Exposes Convex Lattice P2P to venues and embedding applications (covia#587).
 * Use {@link P2PNode} and other Convex components for discovery, signed
 * records, reachability and transport. Add missing general-purpose network
 * features upstream in Convex. This adapter owns the venue's node lifecycle,
 * permission checks, operations, peer snapshots and change events.
 *
 * <p>Off by default: the node runs only while {@code adapters.p2p.join} is
 * true. It uses the venue's key, so its identity on the network is the
 * venue's key-derived {@code did:key}, and it publishes the venue's name and
 * any declared DID in its signed {@code :id} record. It has its own memory
 * store, because a node keeps its root in its store's root slot and the
 * venue's own node server already holds the venue store's. Only public Social
 * data, joined IDs and the node's own identity pass to private adapter state. A
 * separate serving store keeps the node's private records out of peer lookups.
 * A joined node forwards signed Convex point messages over
 * existing routes unless {@code adapters.p2p.relay} is false. Forwarding
 * installs no message handler and starts no venue jobs.</p>
 *
 * <ul>
 *   <li>{@code p2p/peers} — the venue's own entry and every node it knows,
 *       read-only; requires {@code p2p/read} on {@code <venue DID>/p2p}.</li>
 *   <li>{@code p2p/connect} — connect to a node at an address; requires
 *       {@code p2p/manage} on {@code <venue DID>/p2p}. Convex keeps redialling
 *       it until the node stops, or the job is cancelled before it connects; durable bootstrap peers belong in
 *       {@code adapters.p2p.peers}.</li>
 *   <li>{@code p2p/saved}, {@code p2p/save} and {@code p2p/forget} use the
 *       acting principal's {@link SavedPeers} even when the node is off.
 *       These entries never enter the node or its event stream.</li>
 * </ul>
 *
 * <p>Two kinds of state are kept apart. What nodes publish, their signed
 * records, arrives by lattice replication, and the adapter tells
 * {@link #subscribe subscribers} as soon as the lattice changes. Whether a
 * peer is connected is this node's own transient state: it is never
 * published, and since Convex announces connection changes no other way,
 * the adapter also rechecks it every {@code pollMs}.</p>
 *
 * <p>The node runs while the adapter is started and its settings join:
 * {@code stop()}, on disable or replacement, takes it offline. A node that
 * cannot launch, such as on a port in use, is unavailable rather than
 * misconfigured: at start the adapter is left failed, the venue running
 * without it, until {@code venue/adapter/restart}; on a runtime change the
 * change is refused and the previous settings are offered again.</p>
 *
 * <p>Discovery grants no authority. Covia defines what a venue or agent
 * offers and who may invoke it. Embedders decide which peers to save
 * privately and how to present them. Public Social is available to trusted
 * embedders through {@link SocialAdapter#publicPeer}. See the P2P
 * responsibilities in {@code venue/docs/CONFIG.md}.</p>
 */
public class P2PAdapter extends AAdapter implements AutoCloseable {

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(P2PAdapter.class);

	static final String RESOURCE = "p2p";
	static final long DEFAULT_POLL_MS = 1000;
	static final long MIN_POLL_MS = 10;

	/** Event types: a node is newly known, gained or lost its route, changed otherwise, or is no longer listed. */
	public static final String APPEARED = "appeared";
	public static final String CONNECTED = "connected";
	public static final String DISCONNECTED = "disconnected";
	public static final String UPDATED = "updated";
	public static final String REMOVED = "removed";

	public static final String NOT_JOINED =
		"This venue has not joined the P2P network (adapters.p2p.join is not true)";
	public static final String SELF_CONNECT = "That is this venue's own node";
	/** The node named was reached, but refused the first exchange of records, answered late or went away. */
	public static final String CONNECT_FAILED = "%s proved its key but did not complete the first exchange of records";

	/** Refusals of the {@code adapters.p2p} settings. */
	public static final String BAD_PORT = "adapters.p2p.port must be 0 (any free port) to 65535";
	public static final String URL_NOT_STRING = "adapters.p2p.url must be a string";
	public static final String URL_WITHOUT_PORT = "adapters.p2p.url advertises a listener; set adapters.p2p.port too";
	public static final String BAD_URL = "adapters.p2p.url must have a host and a port, such as tcp://host:port";
	public static final String PRIVATE_URL =
		"adapters.p2p.url must name a publicly reachable host, unless adapters.p2p.allowPrivateURL is true";
	public static final String BAD_POLL = "adapters.p2p.pollMs must be at least " + MIN_POLL_MS;
	public static final String PEERS_NOT_ARRAY = "adapters.p2p.peers must be an array of {did, address}";
	/** Two entries name one node, so which address to dial would be a guess; takes both indexes. */
	public static final String PEER_TWICE = "adapters.p2p.peers[%d] and [%d] name the same node; give each node once";
	public static final String NOT_BOOLEAN = "adapters.p2p.%s must be true or false";
	/** The node could not launch with the settings; the reason follows. */
	public static final String LAUNCH_FAILED = "P2P node failed to launch: %s";
	private static final String DIRECTORY_FULL = "The public directory accepts at most " + SocialDirectory.MAX_MEMBERS + " valid hosted DIDs";
	private static final String BAD_PROFILE = "The public profile has invalid node associations";

	static final AString K_JOIN = Strings.intern("join");
	static final AString K_PEERS = Strings.intern("peers");
	static final AString K_POLL_MS = Strings.intern("pollMs");
	static final AString K_ADDRESS = Strings.intern("address");
	static final AString K_JOINED = Strings.intern("joined");
	private static final AString K_IDENTITY = Strings.intern("identity");
	static final AString K_SELF = Strings.intern("self");
	static final AString K_CONNECTED = Strings.intern("connected");
	static final AString K_REACH = Strings.intern("reach");
	static final AString K_TRANSPORTS = Strings.intern("transports");
	static final AString K_RELAY = Strings.intern("relay");
	static final AString K_UPDATED = Strings.intern("updated");
	static final AString K_ALSO_KNOWN_AS = Strings.intern("alsoKnownAs");

	/** How a peer is reached: a route this node dialled, one the peer dialled, relays it lists, or nothing yet. */
	public static final AString OUTBOUND = Strings.intern("outbound");
	public static final AString INBOUND = Strings.intern("inbound");
	public static final AString VIA_RELAY = Strings.intern("relay");
	public static final AString NONE = Strings.intern("none");

	static final AString K_TOTAL = Strings.intern("total");

	/** Most nodes {@code p2p/peers} lists, the best reached first. */
	static final int MAX_LISTED = 200;
	/** Most transports shown for one node. */
	static final int MAX_TRANSPORTS = 8;
	/** Longest DID or transport URL shown for a node. */
	private static final int MAX_ADDRESS = 256;
	private static final Pattern DID_SYNTAX = Pattern.compile("did:[a-z0-9]+:[A-Za-z0-9._:%-]+");
	private static final Pattern URL_SYNTAX = Pattern.compile("[a-z][a-z0-9+.-]*://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+");
	/** How a node is reached, best first. */
	private static final List<AString> REACHES = List.of(OUTBOUND, INBOUND, VIA_RELAY, NONE);

	private static final Keyword ID_DID = Keyword.intern("did");

	private static final Set<AString> SETTINGS = Set.of(Config.ENABLED, K_JOIN, K_RELAY, K_PEERS, K_POLL_MS,
		NodeConfig.PORT, NodeConfig.URL, NodeConfig.ALLOW_PRIVATE_URL);

	/** A change in what the venue's node knows; {@code peer} is the entry as {@code p2p/peers} lists it. */
	public record PeerEvent(String type, AMap<AString, ACell> peer) {
		public AString did() {
			return RT.ensureString(peer.get(Fields.DID));
		}
	}

	/** An event subscription; closing it stops delivery. */
	public interface Subscription extends AutoCloseable {
		@Override
		void close();
	}

	/** A node to connect to. */
	record Peer(AccountKey key, String host, int port) {}

	/** Network participation, forwarding policy, listener and bootstrap settings. */
	record Settings(boolean join, boolean relay, boolean listens, NodeConfig node, List<Peer> peers, long pollMs) {}

	/** One launched node and the peer list last reported for it. */
	private static final class Running {
		final P2PNode node;
		final SocialDirectory directory;
		final PublicRoomHistory history = new PublicRoomHistory();
		final long pollMs;
		volatile boolean closed;
		Thread watcher;
		Map<String, AMap<AString, ACell>> reported = Map.of();
		/** Where to dial each peer for as long as the node runs: a bootstrap peer, or one a connect reached. Guarded by this. */
		final Map<AccountKey, InetSocketAddress> kept = new HashMap<>();
		/** The addresses connects still waiting for a peer gave, in order. Guarded by this. */
		final Map<AccountKey, List<InetSocketAddress>> asked = new HashMap<>();

		Running(P2PNode node, long pollMs) {
			this.node = node;
			this.pollMs = pollMs;
			this.directory = SocialDirectory.open(node);
		}

		LatticeConnectionManager links() {
			return P2PAdapter.links(node);
		}
	}

	private volatile Settings settings = parse(null, false);
	private volatile Running running;
	/** Between {@link #start()} and {@link #stop()}: the node runs while the settings join. Guarded by this. */
	private boolean started;
	private final List<Consumer<PeerEvent>> listeners = new CopyOnWriteArrayList<>();

	@Override
	public String getName() {
		return "p2p";
	}

	@Override
	public String getDescription() {
		return "The venue's node on the Convex P2P network: list the nodes it knows, with their DIDs, "
			+ "names and whether they are connected, and connect it to a peer. Off unless the operator "
			+ "joins the network. Joined nodes relay signed point messages by default. Venue-owned.";
	}

	@Override
	protected void installAssets() {
		installAsset("p2p/peers", "/adapters/p2p/peers.json");
		installAsset("p2p/connect", "/adapters/p2p/connect.json");
		installAsset("p2p/saved", "/adapters/p2p/saved.json");
		installAsset("p2p/save", "/adapters/p2p/save.json");
		installAsset("p2p/forget", "/adapters/p2p/forget.json");
	}

	static final String NO_DIRECTORY = "A private peer directory requires an authenticated principal";

	/** A job-free view of the acting principal's saved nodes, independent of network participation. */
	public SavedPeers savedPeers(RequestContext ctx) {
		AString principal = ctx == null ? null : ctx.getAuthorityDID();
		if (principal == null || ctx.getUserDID() == null || engine.isPublicPrincipal(principal)
				|| engine.isPublicPrincipal(ctx.getUserDID())) throw new AuthException(NO_DIRECTORY);
		return new SavedPeers(engine, ctx, adapterState(ctx.getUserDID()));
	}

	@Override public void deleteUserState(AString did, AdapterState state) {
		state.delete(state.userPath(did, ""));
	}

	/** A later account at the same DID must not inherit a directory opt-in.
	 * Withdraw just that flag, including while the node is offline. */
	@Override public synchronized void onUserDeleted(AString did, AMap<AString, ACell> previousUser) {
		if (engine == null || !Social.isOwnerDID(did)
				|| !DIDKeyAuthorizer.CONVEX.safeAuthorises(did, engine.getAccountKey())) return;
		var node = node();
		if (node != null) node.releaseSocial(did);
		AMap<AString, ACell> saved = RT.ensureMap(adapterState().read(PUBLIC_SOCIAL));
		Index<Keyword, ACell> root = node == null ? RT.ensureIndex(RT.getIn(saved, Fields.DATA)) : node.getCursor().get();
		if (RT.getIn(root, Social.KEY_SOCIAL, did) == null) return;
		var cursor = node == null ? Cursors.root(root) : node.getCursor();
		var social = Social.connect(cursor.path(Social.KEY_SOCIAL),
			DIDKeyAuthorizer.CONVEX, (owner, value) -> did.equals(owner) ? engine.getKeyPair().signData(value) : null,
			engine::currentTimestamp);
		var profile = social.user(did).profile();
		if (!SocialDirectory.isListed(profile, engine.getAccountKey())) return;
		SocialDirectory.setListed(profile, engine.getAccountKey(), false);
		if (node == null) adapterState().write(PUBLIC_SOCIAL, saved.assoc(Fields.DATA, cursor.get()));
		else commitSocial(node);
	}

	@Override public void deleteAgentState(AString agentDID, AdapterState state) {
		state.delete(state.userPath(Principals.userOf(agentDID), agentDID.toString()));
	}

	/**
	 * Takes the settings and, while started, relaunches the node with them.
	 * A node that cannot launch refuses the change, and the venue offers the
	 * settings it had again.
	 *
	 * @throws ConfigurationException if a setting is invalid
	 * @throws UnavailableException if the node cannot launch with them
	 */
	@Override
	public synchronized void configure(AMap<AString, ACell> config, boolean strict) {
		Settings next = parse(config, strict);
		settings = next;
		if (running != null) halt();
		if (started && next.join()) launch(next);
	}

	/**
	 * Launches the node if the settings join the network.
	 *
	 * @throws UnavailableException if the node cannot launch, such as on a
	 *         port in use; the venue keeps running without it until a restart
	 */
	@Override
	public synchronized void start() {
		started = true;
		Settings s = settings;
		if (running == null && s.join()) launch(s);
	}

	@Override
	public synchronized void stop() {
		started = false;
		halt();
	}

	@Override
	public synchronized void close() {
		started = false;
		halt();
	}

	/**
	 * Delivers peer changes without replay. The watcher reports changes during
	 * operation and the thread stopping the node reports removals. Listeners
	 * must return promptly. Subscribe before reading the initial peer list.
	 *
	 * @param listener receives each change
	 * @return the subscription
	 */
	public Subscription subscribe(Consumer<PeerEvent> listener) {
		listeners.add(listener);
		return () -> listeners.remove(listener);
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		try {
			String sub = getSubOperation(meta);
			switch (sub) {
				case "saved", "save", "forget":
					return CompletableFuture.completedFuture(savedPeers(ctx).invoke(sub, input));
				case "peers":
					engine.requireVenueAuthority(ctx, RESOURCE, Abilities.P2P_READ);
					return CompletableFuture.completedFuture(peers());
				case "connect":
					engine.requireVenueAuthority(ctx, RESOURCE, Abilities.P2P_MANAGE);
					return connect(input);
				default:
					throw new UnsupportedException("Unknown p2p operation: " + sub);
			}
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	// ========== Operations ==========

	private ACell peers() {
		Running r = running;
		if (r == null) return Maps.of(K_JOINED, CVMBool.FALSE, K_PEERS, Vectors.empty());
		List<AMap<AString, ACell>> known = List.copyOf(list(r.node).values());
		return Maps.of(K_JOINED, CVMBool.TRUE,
			K_SELF, describe(r.node, engine.getAccountKey()),
			K_PEERS, Vectors.create(listed(known, MAX_LISTED)),
			K_TOTAL, CVMLong.create(known.size()));
	}

	/** At most {@code max} of {@code known}, in the order given: the best reached, then the latest updated. */
	static List<AMap<AString, ACell>> listed(List<AMap<AString, ACell>> known, int max) {
		if (known.size() <= max) return known;
		Comparator<AMap<AString, ACell>> best = Comparator.comparingInt(peer -> REACHES.indexOf(peer.get(K_REACH)));
		Set<ACell> kept = new HashSet<>();
		known.stream()
			.sorted(best.thenComparing(P2PAdapter::updated, Comparator.reverseOrder()))
			.limit(max)
			.forEach(peer -> kept.add(peer.get(Fields.DID)));
		return known.stream().filter(peer -> kept.contains(peer.get(Fields.DID))).toList();
	}

	private static long updated(AMap<AString, ACell> peer) {
		return (peer.get(K_UPDATED) instanceof CVMLong at) ? at.longValue() : 0;
	}

	private CompletableFuture<ACell> connect(ACell input) {
		Running r = running;
		if (r == null) return CompletableFuture.failedFuture(new UnsupportedException(NOT_JOINED));
		Peer peer;
		try {
			peer = peer(input, "input");
		} catch (IllegalArgumentException e) {
			// The peer parser also reads operator config; here it read this call's input
			throw new InvalidInputException(e.getMessage(), e);
		}
		if (peer.key().equals(engine.getAccountKey())) {
			return CompletableFuture.failedFuture(new InvalidInputException(SELF_CONNECT));
		}
		CompletableFuture<ACell> answer = new CompletableFuture<>();
		resolve(peer).thenCompose(address -> ask(r, peer.key(), address, answer)).whenComplete((connection, failure) -> {
			if (failure != null) answer.completeExceptionally(connectFailure(peer.key(), failure));
			else answer.complete(Maps.of(Fields.DID, UCAN.toDIDKey(peer.key()), K_CONNECTED, CVMBool.TRUE));
		});
		return answer;
	}

	/** What a connect's failure means to its caller: a peer failing it is expected, anything else is as it came. */
	private static Throwable connectFailure(AccountKey key, Throwable failure) {
		Throwable cause = unwrap(failure);
		if (cause instanceof RuntimeException || cause instanceof Error) return failure;
		return new UnavailableException(CONNECT_FAILED.formatted(UCAN.toDIDKey(key)), cause);
	}

	private static CompletableFuture<InetSocketAddress> resolve(Peer peer) {
		return CompletableFuture.supplyAsync(() -> new InetSocketAddress(peer.host(), peer.port()), VIRTUAL_EXECUTOR);
	}

	/** Dials a peer for {@code answer}, which may already be cancelled, and settles the ask when that completes. */
	private static CompletableFuture<Convex> ask(Running r, AccountKey key, InetSocketAddress address,
			CompletableFuture<ACell> answer) {
		CompletableFuture<Convex> connection;
		synchronized (r) {
			if (answer.isDone()) return CompletableFuture.failedFuture(new CancellationException());
			r.asked.computeIfAbsent(key, k -> new ArrayList<>()).add(address);
			connection = r.node.connect(key, address);
		}
		answer.whenComplete((result, failure) -> settle(r, key, address, failure == null));
		return connection;
	}

	/**
	 * Ends one connect's ask. Convex redials whatever address it was last given
	 * for a peer, so a connect that was cancelled or failed hands the peer back to
	 * whoever else wants it, at the address they gave, or has it dropped.
	 */
	private static void settle(Running r, AccountKey key, InetSocketAddress address, boolean reached) {
		synchronized (r) {
			List<InetSocketAddress> waiting = r.asked.get(key);
			waiting.remove(address);
			if (waiting.isEmpty()) r.asked.remove(key);
			if (reached) r.kept.put(key, address);
			// A node being stopped forgets its peers itself
			if (reached || r.closed) return;
			InetSocketAddress next = waiting.isEmpty() ? r.kept.get(key) : waiting.getLast();
			// A route there already is, such as one discovery made, is not this connect's to close
			if (next == null) r.links().releasePeer(key, true);
			else if (!next.equals(address)) r.links().addPeer(key, next);
		}
	}

	private static LatticeConnectionManager links(P2PNode node) {
		return group(node).getConnectionManager();
	}

	private static LatticePropagator group(P2PNode node) {
		return node.getNodeServer().getPropagators().get(0);
	}

	// ========== Node lifecycle ==========

	/**
	 * Borrows the running node for trusted in-process code, or returns null
	 * while offline. This gives full node access. Never pass it to agents or
	 * remote callers, or close it. Discard borrowed components and watches
	 * on stop, reconfiguration or adapter replacement and reacquire the node
	 * from the current adapter. A concurrent stop can invalidate it at any time.
	 */
	public P2PNode node() {
		Running r = running;
		return (r == null) ? null : r.node;
	}

	/** Borrow the running node's public Social directory, or null while
	 * offline. Same lifetime as {@link #node()}. Only the adapter closes it. */
	public SocialDirectory directory() {
		Running r = running;
		return r == null ? null : r.directory;
	}

	PublicRoomHistory publicHistory(P2PNode node) {
		Running r = running;
		if (r == null || r.node != node) throw new UnavailableException(NOT_JOINED);
		return r.history;
	}

	/**
	 * Launches a node for {@code s}; caller holds this adapter's lock.
	 *
	 * @throws UnavailableException if the node cannot launch, such as on a
	 *         port already in use
	 */
	private void launch(Settings s) {
		var store = new MemoryStore();
		var saved = adapterState().read(PUBLIC_SOCIAL);
		if (saved != null) store.setRootData(RT.getIn(saved, Fields.DATA));
		// A peer can request cells by hash. Only materialise the public projection
		// in the store from which Convex answers those requests.
		var serving = new MemoryStore();
		P2PNode node;
		try {
			node = P2PNode.create(store, serving, s.node(), LatticePropagatorConfig.from(s.node()),
				engine.getKeyPair(), P2PLattice.NODE_ROOT, DIDKeyAuthorizer.CONVEX);
		} catch (RuntimeException e) {
			serving.close();
			store.close();
			throw e;
		}
		Running r;
		try {
			if (saved != null) {
				AVector<Blob> joined = RT.ensureVector(RT.getIn(saved, K_JOINED));
				for (Blob room : joined) node.joinRoom(room);
			}
			if (s.listens()) node.serveAllInbound();
			if (s.relay()) node.relayMessages();
			node.launch();
			publishIdentity(node, RT.ensureHashMap(RT.getIn(saved, K_IDENTITY)));
			r = new Running(node, s.pollMs());
		} catch (IOException e) {
			closeQuietly(node);
			throw new UnavailableException(LAUNCH_FAILED.formatted(e.getMessage()), e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			closeQuietly(node);
			throw new IllegalStateException("Interrupted launching the P2P node", e);
		} catch (RuntimeException e) {
			closeQuietly(node);
			throw e;
		}
		running = r;
		for (Peer peer : s.peers()) {
			resolve(peer).thenCompose(address -> {
				synchronized (r) {
					r.kept.put(peer.key(), address);
					return node.connect(peer.key(), address);
				}
			}).exceptionally(e -> {
				log.warn("P2P bootstrap peer {} at {}:{} not reached yet: {}",
					UCAN.toDIDKey(peer.key()), peer.host(), peer.port(), e.getMessage());
				return null;
			});
		}
		r.watcher = Thread.ofVirtual().name("p2p-watcher").start(() -> watch(r));
	}

	private static final String PUBLIC_SOCIAL = "publicSocial";

	/** Capture public Social, join choices and our own identity. No node contacts,
	 * private key, venue root or local Social collection enters this value. */
	private void saveSocial(P2PNode node) {
		var root = node.getCursor().get();
		var joined = node.joinedRooms();
		ACell social = root.get(Social.KEY_SOCIAL);
		ACell rooms = RT.getIn(root, Keywords.APP, PublicRooms.KEY);
		var previous = adapterState().read(PUBLIC_SOCIAL);
		Index<Keyword, ACell> saved = Index.none();
		if (social != null) saved = saved.assoc(Social.KEY_SOCIAL, social);
		if (rooms != null) saved = saved.assoc(Keywords.APP, Index.create(PublicRooms.KEY, rooms));
		ACell value = Maps.of(Fields.DATA, saved, K_JOINED, Vectors.create(joined), K_IDENTITY, node.p2p().getIdentity());
		if (!value.equals(previous)) adapterState().write(PUBLIC_SOCIAL, value);
	}

	/** Publish work on this exact node and commit the public projection to the venue. */
	void syncSocial(P2PNode node) {
		synchronized (this) {
			if (node != node()) throw new UnavailableException(NOT_JOINED);
			commitSocial(node);
		}
		engine.flush();
	}

	/** Serialise profile edits with the capacity check and node replacement. */
	void setListed(SocialPeer peer, boolean listed) {
		synchronized (this) {
			var node = peer.node();
			boolean before = peer.listed();
			if (listed && !before) {
				var members = listedUsers(node);
				members.add(peer.did());
				// Check before signing a profile that may replicate immediately.
				directoryMetadata(null, members);
			}
			if (listed != before) {
				try {
					SocialDirectory.setListed(peer.self().profile(), engine.getAccountKey(), listed);
				} catch (IllegalArgumentException e) {
					throw new InvalidInputException(BAD_PROFILE, e);
				}
			}
			commitSocial(node);
		}
		engine.flush();
	}

	private void commitSocial(P2PNode node) {
		node.getApplication().sync();
		publishIdentity(node, null);
		saveSocial(node);
	}

	/** A replicated profile may be from anywhere. Only a live local user
	 * can opt into this node's directory. Never enumerate contacts or follows. */
	private Set<AString> listedUsers(P2PNode node) {
		var members = new TreeSet<AString>();
		var social = node.social().snapshot();
		if (!social.exists()) return members;
		var graph = social.value();
		for (long i = 0; i < graph.count(); i++) {
			if (graph.entryAt(i).getKey() instanceof AString did && SocialAdapter.hostedUser(engine, did)
					&& SocialDirectory.isListed(social.user(did).profile(), engine.getAccountKey())) {
				members.add(did);
			}
		}
		return members;
	}

	private static AHashMap<Keyword, ACell> directoryMetadata(AHashMap<Keyword, ACell> metadata, Set<AString> members) {
		try {
			return SocialDirectory.metadata(metadata, members);
		} catch (IllegalArgumentException e) {
			throw new InvalidInputException(DIRECTORY_FULL, e);
		}
	}

	/** Carry forward unrelated metadata and the identity clock, never a
	 * saved member list. Pinning serves a restored profile without a signer. */
	private void publishIdentity(P2PNode node, AHashMap<Keyword, ACell> saved) {
		AccountKey self = engine.getAccountKey();
		AString declared = engine.getDIDString();
		P2PUser user = node.p2p();
		var current = user.getIdentity();
		var previous = current == null ? saved : current;
		AHashMap<Keyword, ACell> metadata = RT.ensureHashMap(RT.getIn(previous, Keywords.METADATA));
		if (metadata == null) metadata = Maps.empty();
		metadata = declared.equals(UCAN.toDIDKey(self)) ? metadata.dissoc(ID_DID) : metadata.assoc(ID_DID, declared);
		var members = listedUsers(node);
		metadata = directoryMetadata(metadata, members);
		if (current == null || !Objects.equals(metadata, current.get(Keywords.METADATA))) {
			for (AString did : members) node.pinSocial(did);
			var time = RT.ensureLong(RT.getIn(previous, Keywords.TIMESTAMP));
			long timestamp = engine.currentTimestamp().longValue();
			if (time != null) timestamp = Math.max(timestamp, Math.incrementExact(time.longValue()));
			user.setIdentity(P2PLattice.createIdentity(engine.config().getName(), Vectors.of(self), metadata, timestamp));
			user.sync();
		}
		node.getNodeServer().getHost().sync();
	}

	/** Stops the running node, if any; caller holds this adapter's lock. */
	private void halt() {
		Running r = running;
		running = null;
		if (r != null) shut(r);
	}

	private void shut(Running r) {
		r.closed = true;
		r.history.close();
		if (r.watcher != null && r.watcher != Thread.currentThread()) r.watcher.interrupt();
		var node = r.node;
		var host = node.getNodeServer().getHost();
		// The host may still need cells acquired in the serving store at close.
		try (var store = host.store(); var serving = group(node).getStore(); host) {
			try (node; var directory = r.directory) {
				node.getApplication().sync();
				host.sync();
			} finally {
				// Include the last inbound merge before dropping the acquisition store.
				saveSocial(node);
			}
		} catch (IOException e) {
			log.warn("Unable to finish P2P shutdown", e);
		} finally {
			report(r, Map.of(), true);
		}
	}

	/**
	 * Reports after every lattice change, so published records show as soon
	 * as they replicate, and at least every {@code pollMs} for the local
	 * connection state, which Convex announces no other way.
	 */
	private void watch(Running r) {
		LatticePropagator propagator = group(r.node);
		while (!r.closed) {
			// Taken before the read, so a change during it ends the next wait
			CompletableFuture<ACell> changed = propagator.nextAnnounce();
			try {
				report(r, list(r.node), false);
				synchronized (this) {
					if (running == r) saveSocial(r.node);
				}
			} catch (RuntimeException e) {
				log.debug("P2P peer refresh failed", e);
			}
			try {
				changed.get(r.pollMs, TimeUnit.MILLISECONDS);
			} catch (TimeoutException e) {
				// No lattice change: recheck the connections
			} catch (InterruptedException e) {
				return;
			} catch (ExecutionException | CancellationException e) {
				// A failed announce must not turn the wait into a spin
				try {
					Thread.sleep(r.pollMs);
				} catch (InterruptedException stop) {
					return;
				}
			}
		}
	}

	/** Records {@code next} as the reported list and tells listeners what changed, outside any lock. */
	private void report(Running r, Map<String, AMap<AString, ACell>> next, boolean last) {
		List<PeerEvent> events = new ArrayList<>();
		synchronized (r) {
			if (r.closed && !last) return;
			Map<String, AMap<AString, ACell>> previous = r.reported;
			for (Map.Entry<String, AMap<AString, ACell>> e : next.entrySet()) {
				AMap<AString, ACell> before = previous.get(e.getKey());
				AMap<AString, ACell> after = e.getValue();
				if (before == null) {
					events.add(new PeerEvent(APPEARED, after));
				} else if (!before.equals(after)) {
					boolean was = CVMBool.TRUE.equals(before.get(K_CONNECTED));
					boolean is = CVMBool.TRUE.equals(after.get(K_CONNECTED));
					events.add(new PeerEvent((was == is) ? UPDATED : (is ? CONNECTED : DISCONNECTED), after));
				}
			}
			for (Map.Entry<String, AMap<AString, ACell>> e : previous.entrySet()) {
				if (!next.containsKey(e.getKey())) events.add(new PeerEvent(REMOVED, e.getValue()));
			}
			r.reported = next;
		}
		for (PeerEvent event : events) {
			for (Consumer<PeerEvent> listener : listeners) {
				try {
					listener.accept(event);
				} catch (RuntimeException e) {
					log.warn("P2P peer listener failed", e);
				}
			}
		}
	}

	private static void closeQuietly(P2PNode node) {
		var host = node.getNodeServer().getHost();
		// The node stops networking. The adapter also owns the host and both stores.
		try (var store = host.store(); var serving = group(node).getStore(); host; node) {
			// Closed in reverse order, even if launch failed.
		} catch (IOException | RuntimeException e) {
			log.debug("Closing P2P node failed", e);
		}
	}

	// ========== Peer list ==========

	/** Every node known to {@code node} except the venue itself, by DID. */
	private Map<String, AMap<AString, ACell>> list(P2PNode node) {
		AccountKey self = engine.getAccountKey();
		LatticeConnectionManager links = links(node);
		Set<AccountKey> routes = links.getAuthenticatedRouteKeys();
		Set<AccountKey> keys = new HashSet<>(routes);
		AHashMap<ACell, SignedData<ACell>> nodes = owners(node, P2PLattice.KEY_P2P, P2PLattice.KEY_NODES);
		if (nodes != null) {
			// Keys decoded from the network arrive as plain blobs
			for (long i = 0; i < nodes.count(); i++) {
				AccountKey key = RT.ensureAccountKey(nodes.entryAt(i).getKey());
				if (key != null) keys.add(key);
			}
		}
		keys.remove(self);
		Map<String, AMap<AString, ACell>> out = new TreeMap<>();
		for (AccountKey key : keys) {
			AMap<AString, ACell> entry = describe(node, key);
			AString reach;
			if (routes.contains(key)) {
				Convex outbound = links.getConnection(key);
				reach = (outbound != null && outbound.isConnected()) ? OUTBOUND : INBOUND;
			} else {
				AVector<?> pops = RT.ensureVector(RT.getIn(signedValue(nodes, key), Keywords.POPS));
				reach = (pops != null && pops.count() > 0) ? VIA_RELAY : NONE;
			}
			entry = entry.assoc(K_CONNECTED, CVMBool.of(routes.contains(key))).assoc(K_REACH, reach);
			out.put(entry.get(Fields.DID).toString(), entry);
		}
		return out;
	}

	/**
	 * One node's entry from its signed NodeInfo and identity records. Both come
	 * from the network and agents read them, so a value of the wrong type or
	 * form is left out: a name or version must be plain text, an address a DID
	 * or a URL.
	 */
	private static AMap<AString, ACell> describe(P2PNode node, AccountKey key) {
		AString did = UCAN.toDIDKey(key);
		AMap<AString, ACell> entry = Maps.of(Fields.DID, did);
		ACell info = signedValue(owners(node, P2PLattice.KEY_P2P, P2PLattice.KEY_NODES), key);
		if (info != null) {
			AVector<?> transports = RT.ensureVector(RT.getIn(info, Keywords.TRANSPORTS));
			if (transports != null) {
				AVector<AString> urls = Vectors.empty();
				for (long i = 0; i < transports.count() && urls.count() < MAX_TRANSPORTS; i++) {
					AString url = address(transports.get(i), URL_SYNTAX);
					if (url != null) urls = urls.conj(url);
				}
				entry = entry.assoc(K_TRANSPORTS, urls);
			}
			entry = entry.assoc(K_RELAY, CVMBool.of(CVMBool.TRUE.equals(RT.getIn(info, Keywords.RELAY))));
			AString version = plain(RT.getIn(info, Keywords.VERSION));
			if (version != null) entry = entry.assoc(Fields.VERSION, version);
			CVMLong updated = RT.ensureLong(RT.getIn(info, Keywords.TIMESTAMP));
			if (updated != null) entry = entry.assoc(K_UPDATED, updated);
		}
		ACell identity = signedValue(owners(node, P2PLattice.KEY_ID), key);
		if (identity != null) {
			AString name = plain(RT.getIn(identity, P2PLattice.ID_NAME));
			if (name != null) entry = entry.assoc(Fields.NAME, name);
			AString declared = address(RT.getIn(identity, P2PLattice.ID_METADATA, ID_DID), DID_SYNTAX);
			if (declared != null && !declared.equals(did)) entry = entry.assoc(K_ALSO_KNOWN_AS, Vectors.of(declared));
		}
		return entry;
	}

	/** A name or version as a node published it, or null when it isn't one {@link SavedPeers} would take. */
	static AString plain(ACell value) {
		AString text = RT.ensureString(value);
		return (text != null && text.count() <= MAX_ADDRESS && SavedPeers.isPlain(text.toString())) ? text : null;
	}

	/** A DID or URL as a node published it, or null when it isn't written as one. */
	private static AString address(ACell value, Pattern syntax) {
		AString text = RT.ensureString(value);
		return (text != null && text.count() <= MAX_ADDRESS && syntax.matcher(text.toString()).matches()) ? text : null;
	}

	@SuppressWarnings("unchecked")
	private static AHashMap<ACell, SignedData<ACell>> owners(P2PNode node, Keyword... path) {
		ACell value = node.getCursor().getOrDefault(null, path);
		return (value instanceof AHashMap<?, ?> map) ? (AHashMap<ACell, SignedData<ACell>>) map : null;
	}

	private static ACell signedValue(AHashMap<ACell, SignedData<ACell>> owners, AccountKey key) {
		if (owners == null) return null;
		ACell slot = owners.get(key);
		return (slot instanceof SignedData<?> signed) ? signed.getValue() : null;
	}

	// ========== Configuration ==========

	/**
	 * Validates the whole configuration. {@code port}, {@code url} and
	 * {@code allowPrivateURL} pass to Convex's {@link NodeConfig} as they are;
	 * without {@code port} the node opens no listener and only dials out.
	 *
	 * @throws ConfigurationException for a setting it refuses
	 */
	static Settings parse(AMap<AString, ACell> config, boolean strict) {
		if (config == null) config = Maps.empty();
		if (strict) {
			String unknown = SettingPaths.unknown("adapters.p2p", config, SETTINGS);
			if (unknown != null) throw new ConfigurationException(unknown);
		}
		boolean join = bool(config, K_JOIN, false);
		boolean relay = bool(config, K_RELAY, true);
		boolean allowPrivate = bool(config, NodeConfig.ALLOW_PRIVATE_URL, false);
		AMap<AString, ACell> node = Maps.of(NodeConfig.PORT, CVMLong.create(-1),
			NodeConfig.ALLOW_PRIVATE_URL, CVMBool.of(allowPrivate));
		ACell rawPort = config.get(NodeConfig.PORT);
		boolean listens = rawPort != null;
		if (listens) {
			CVMLong port = RT.ensureLong(rawPort);
			if (port == null || port.longValue() < 0 || port.longValue() > 65535) {
				throw new ConfigurationException(BAD_PORT);
			}
			node = node.assoc(NodeConfig.PORT, port);
		}
		ACell rawUrl = config.get(NodeConfig.URL);
		if (rawUrl != null) {
			AString url = RT.ensureString(rawUrl);
			if (url == null) throw new ConfigurationException(URL_NOT_STRING);
			if (!listens) throw new ConfigurationException(URL_WITHOUT_PORT);
			if (NodeConfig.validatePublicURL(url.toString(), allowPrivate) != null) {
				boolean usable = NodeConfig.validatePublicURL(url.toString(), true) == null;
				throw new ConfigurationException(usable ? PRIVATE_URL : BAD_URL);
			}
			node = node.assoc(NodeConfig.URL, url);
		}
		long pollMs = DEFAULT_POLL_MS;
		ACell rawPoll = config.get(K_POLL_MS);
		if (rawPoll != null) {
			CVMLong poll = RT.ensureLong(rawPoll);
			if (poll == null || poll.longValue() < MIN_POLL_MS) throw new ConfigurationException(BAD_POLL);
			pollMs = poll.longValue();
		}
		List<Peer> peers = new ArrayList<>();
		ACell rawPeers = config.get(K_PEERS);
		if (rawPeers != null) {
			AVector<ACell> entries = RT.ensureVector(rawPeers);
			if (entries == null) throw new ConfigurationException(PEERS_NOT_ARRAY);
			Map<AccountKey, Long> seen = new HashMap<>();
			for (long i = 0; i < entries.count(); i++) {
				Peer peer;
				try {
					peer = peer(entries.get(i), "adapters.p2p.peers[" + i + "]");
				} catch (IllegalArgumentException e) {
					// The peer parser also reads a connect call's input; here it read the settings
					throw new ConfigurationException(e.getMessage(), e);
				}
				Long first = seen.putIfAbsent(peer.key(), i);
				if (first != null) throw new ConfigurationException(PEER_TWICE.formatted(first, i));
				peers.add(peer);
			}
		}
		return new Settings(join, relay, listens, NodeConfig.create(node), List.copyOf(peers), pollMs);
	}

	private static boolean bool(AMap<AString, ACell> config, AString key, boolean defaultValue) {
		ACell value = config.get(key);
		if (value == null) return defaultValue;
		if (!(value instanceof CVMBool b)) throw new ConfigurationException(NOT_BOOLEAN.formatted(key));
		return b.booleanValue();
	}

	/** Parses {@code {did, address}}: a {@code did:key} and {@code host:port} or {@code tcp://host:port}. */
	static Peer peer(ACell raw, String where) {
		AString did = RT.ensureString(RT.getIn(raw, Fields.DID));
		AccountKey key = (did == null) ? null : UCAN.fromDIDKey(did);
		if (key == null) throw new IllegalArgumentException(where + ".did must be a did:key");
		AString address = RT.ensureString(RT.getIn(raw, K_ADDRESS));
		if (address == null) throw new IllegalArgumentException(where + ".address must be host:port or tcp://host:port");
		String text = address.toString();
		try {
			URI uri = new URI(text.contains("://") ? text : "tcp://" + text);
			if (!"tcp".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() <= 0) {
				throw new IllegalArgumentException(where + ".address must be host:port or tcp://host:port");
			}
			return new Peer(key, uri.getHost(), uri.getPort());
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException(where + ".address must be host:port or tcp://host:port");
		}
	}
}
