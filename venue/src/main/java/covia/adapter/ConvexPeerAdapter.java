package covia.adapter;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import convex.api.Convex;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.cvm.Peer;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.store.MemoryStore;
import convex.peer.API;
import convex.peer.PeerException;
import convex.peer.Server;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.utils.SettingPaths;
import covia.venue.Config;
import covia.venue.RequestContext;

/**
 * Owns one ephemeral Convex consensus peer per opted-in venue. Client work
 * stays in {@link ConvexAdapter}. The peer, its store and its signing key
 * never belong to the venue's lattice node or to a client.
 */
public final class ConvexPeerAdapter extends AAdapter implements AutoCloseable {
	public static final String NAME = "convex-peer";
	static final AString TEST_NETWORK = Strings.intern("testNetwork");
	static final AString GENESIS_KEY = Strings.intern("genesisKey");
	static final AString CONFIGURED = Strings.intern("configured");
	static final AString RUNNING = Strings.intern("running");
	static final AString NETWORK_ID = Strings.intern("networkId");
	static final AString PEER_KEY = Strings.intern("peerKey");
	static final AString STATE_POSITION = Strings.intern("statePosition");
	static final AString FINALITY_POINT = Strings.intern("finalityPoint");
	static final AString STATE_TIME = Strings.intern("stateTime");
	static final AString INBOUND = Strings.intern("inboundConnections");
	static final AString DISCARD_NETWORK = Strings.intern("discardNetwork");
	private static final Set<AString> SETTINGS = Set.of(Config.ENABLED, TEST_NETWORK, GENESIS_KEY, Fields.PORT);

	static final String BAD_MODE = "adapters.convex-peer.testNetwork must be a boolean";
	static final String BAD_PORT = "adapters.convex-peer.port must be an integer from 0 to 65535";
	static final String BAD_KEY = "adapters.convex-peer.genesisKey must be a 64-digit hexadecimal public key";
	static final String OFF = "The operator must enable adapters.convex-peer.testNetwork first";
	static final String STOP_FIRST = "Stop the temporary Convex network before changing its settings";
	static final String DISCARD_REQUIRED = "Ledger preserved. Check status and obtain approval for that exact networkId before passing it as discardNetwork. Never substitute a changed ID";
	static final String NOT_RUNNING = "The embedded Convex peer is unavailable. Check convex-peer/status with the operator. Starting a stopped peer creates a fresh ledger";
	static final String START_FAILED = "Could not start the embedded Convex peer. Ask the operator to check the venue logs and whether the configured loopback port is in use";
	static final String INTERRUPTED = "Interrupted starting the embedded Convex peer";
	static final String UNKNOWN_OPERATION = "Unknown convex-peer operation: ";

	private record Settings(boolean testNetwork, Integer port, AccountKey genesisKey) {}
	private Settings settings = new Settings(false, null, null);
	// Lifecycle changes and client creation share this monitor. A queued
	// operation cannot bring back a peer after the adapter has been disabled.
	private boolean started;
	private Server server;

	@Override public String getName() { return NAME; }

	@Override public String getDescription() {
		return "Inspect, start and stop the venue's temporary Convex consensus peer";
	}

	@Override protected void installAssets() {
		installSkill("convex/convex-peer", "/skills/convex-peer.json");
		installAsset("convex-peer/status", "/adapters/convex-peer/status.json");
		installAsset("convex-peer/start", "/adapters/convex-peer/start.json");
		installAsset("convex-peer/stop", "/adapters/convex-peer/stop.json");
	}

	private static Settings parse(AMap<AString, ACell> config, boolean strict) {
		if (config == null) config = Maps.empty();
		if (strict) {
			String unknown = SettingPaths.unknown("adapters.convex-peer", config, SETTINGS);
			if (unknown != null) throw new ConfigurationException(unknown);
		}
		ACell test = config.get(TEST_NETWORK);
		if (config.containsKey(TEST_NETWORK) && !(test instanceof CVMBool)) throw new ConfigurationException(BAD_MODE);
		Integer port = null;
		if (config.containsKey(Fields.PORT)) {
			if (!(config.get(Fields.PORT) instanceof CVMLong value) || value.longValue() < 0 || value.longValue() > 65535) {
				throw new ConfigurationException(BAD_PORT);
			}
			port = (int) value.longValue();
		}
		AccountKey key = null;
		if (config.containsKey(GENESIS_KEY)) {
			if (!(config.get(GENESIS_KEY) instanceof AString text)
					|| (key = AccountKey.fromHexOrNull(text)) == null) throw new ConfigurationException(BAD_KEY);
		}
		if (!CVMBool.TRUE.equals(test) && (port != null || key != null)) throw new ConfigurationException(OFF);
		return new Settings(CVMBool.TRUE.equals(test), port, key);
	}

	@Override public synchronized void configure(AMap<AString, ACell> config, boolean strict) {
		Settings next = parse(config, strict);
		if (settings.equals(next)) return;
		releaseStoppedServer();
		if (server != null) throw new ConfigurationException(STOP_FIRST);
		if (started && next.testNetwork()) server = launch(next);
		settings = next;
	}

	@Override public synchronized void start() {
		if (settings.testNetwork()) ensureRunning();
		started = true;
	}

	@Override public synchronized void stop() {
		started = false;
		halt();
	}

	@Override public void close() { stop(); }

	private static Server launch(Settings settings) {
		// Require the listener-aware Convex API even when opening a port.
		// Older peers ignored :bind-address and listened on every interface.
		Integer noListener = convex.peer.Config.NO_LISTENER;
		AKeyPair peer = AKeyPair.generate();
		MemoryStore store = new MemoryStore();
		try {
			var config = convex.peer.Config.of(
				Keywords.KEYPAIR, peer, Keywords.STORE, store,
				Keywords.PERSIST, false, Keywords.RESTORE, false,
				Keywords.AUTO_MANAGE, false, Keywords.FAUCET, false,
				Keywords.OUTGOING_CONNECTIONS, 0,
				Keywords.PORT, settings.port() == null ? noListener : settings.port());
			if (settings.port() != null) config.put(Keywords.BIND_ADDRESS, "127.0.0.1");
			if (settings.genesisKey() != null) {
				var genesis = Init.createState(settings.genesisKey(), List.of(peer.getAccountKey()));
				config.put(Keywords.STATE, convex.peer.Config.applyGenesisProtocol(genesis, config));
			}
			return API.launchPeer(config);
		} catch (InterruptedException e) {
			store.close();
			Thread.currentThread().interrupt();
			throw new UnavailableException(INTERRUPTED, e);
		} catch (PeerException e) {
			store.close();
			throw new UnavailableException(START_FAILED, e);
		} catch (RuntimeException | Error e) {
			store.close();
			throw e;
		}
	}

	/** A server can shut down independently. Loss of liveness alone must never discard a ledger. */
	private void releaseStoppedServer() {
		if (server != null && !server.isRunning()) halt();
	}

	private void ensureRunning() {
		releaseStoppedServer();
		if (server == null) server = launch(settings);
		if (!server.isLive()) throw new UnavailableException(NOT_RUNNING);
	}

	private void halt() {
		Server previous = server;
		server = null;
		if (previous == null) return;
		try {
			previous.close();
		} finally {
			// A store supplied by the caller is caller-owned.
			previous.getStore().close();
		}
	}

	/** New uncredentialed client per call, with no fallback to a different network. */
	synchronized Convex connect() {
		if (server == null || !server.isLive()) throw new UnavailableException(NOT_RUNNING).recording(ConvexAdapter.NOT_SENT, null);
		return Convex.connect(server);
	}

	@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		CompletableFuture<ACell> pending = new CompletableFuture<>();
		return pending.completeAsync(() -> {
			String op = getSubOperation(meta);
			switch (op) {
				case "status":
					engine.requireVenueAuthority(ctx, NAME, Abilities.CONVEX_PEER_READ);
					return status();
				case "start", "stop":
					engine.requireVenueAuthority(ctx, NAME, Abilities.CONVEX_PEER_MANAGE);
					return manage(ctx, pending, op, input);
				default:
					throw new UnsupportedException(UNKNOWN_OPERATION + op);
			}
		}, VIRTUAL_EXECUTOR);
	}

	private synchronized ACell manage(RequestContext ctx, CompletableFuture<?> pending, String op, ACell input) {
		// Cancelling a future does not interrupt a worker waiting for this monitor.
		// Once admitted, finish the transition even if the caller stops waiting.
		if (pending.isCancelled() || (ctx.getJob() != null && ctx.getJob().isFinished())
				|| (ctx.getCancellation() != null && ctx.getCancellation().isCancelled())) {
			throw new CancellationException();
		}
		if (!started) throw new UnavailableException(NOT_RUNNING);
		if (!settings.testNetwork()) throw new UnsupportedException(OFF);
		if ("start".equals(op)) {
			ensureRunning();
		} else if (server != null) {
			if (server.isRunning() && !networkId(server.getPeer()).equals(RT.getIn(input, DISCARD_NETWORK))) {
				throw new InvalidInputException(DISCARD_REQUIRED);
			}
			halt();
		}
		return Maps.of(RUNNING, server != null);
	}

	private static AString networkId(Peer peer) {
		return Strings.create(peer.getNetworkID().toHexString());
	}

	private synchronized ACell status() {
		if (server == null || !server.isRunning()) return Maps.of(CONFIGURED, settings.testNetwork(), RUNNING, false);
		AMap<AString, ACell> result = Maps.of(CONFIGURED, settings.testNetwork(), RUNNING, server.isLive());
		Peer peer = server.getPeer();
		result = result.assoc(NETWORK_ID, networkId(peer))
			.assoc(PEER_KEY, Strings.create(peer.getPeerKey().toHexString()))
			.assoc(STATE_POSITION, CVMLong.create(peer.getStatePosition()))
			.assoc(FINALITY_POINT, CVMLong.create(peer.getFinalityPoint()))
			.assoc(STATE_TIME, peer.getConsensusState().getTimestamp())
			.assoc(INBOUND, CVMLong.create(server.getInboundConnectionCount()));
		if (server.getPort() != null) result = result.assoc(Fields.PORT, CVMLong.create(server.getPort()));
		return result;
	}
}
