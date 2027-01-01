package covia.venue.server;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.channels.ServerSocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.http.UriCompliance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.PFXTools;
import convex.core.data.Blob;
import convex.core.lang.RT;
import convex.core.util.FileUtils;
import convex.core.util.Shutdown;
import convex.core.store.AStore;
import convex.core.data.Hash;
import convex.core.data.Ref;
import convex.etch.EtchConfig;
import convex.etch.EtchStore;
import convex.core.util.Utils;
import convex.lattice.LatticeHost;
import convex.node.NodeConfig;
import convex.node.NodeServer;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.ConflictException;
import covia.exception.CoviaException;
import covia.exception.FaultException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.venue.Config;
import covia.venue.TrustedProxies;
import covia.venue.CoviaApplication;
import covia.venue.Engine;
import covia.venue.VenueClock;
import covia.venue.StoreControl;
import covia.venue.LocalVenue;
import convex.dlfs.DLFSDriveManager;
import convex.dlfs.DLFSDrives;
import convex.dlfs.DLFSWebDAV;
import covia.adapter.DLFSAdapter;
import covia.venue.api.A2A;
import covia.venue.api.ApiErrors;
import covia.venue.api.CoviaAPI;
import covia.venue.api.MCP;
import covia.venue.relay.RelayAnswer;
import covia.venue.relay.RelayRequest;
import covia.venue.relay.RelaySettings;
import covia.venue.api.UserAPI;
import covia.venue.auth.LoginProviders;
import covia.venue.auth.VenueAuthenticator;
import io.javalin.util.JavalinBindException;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.config.RoutesConfig;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HttpResponseException;
import io.javalin.http.InternalServerErrorResponse;
import io.javalin.http.staticfiles.Location;
import io.javalin.openapi.plugin.OpenApiPlugin;
import io.javalin.openapi.plugin.redoc.ReDocPlugin;
import io.javalin.openapi.plugin.swagger.SwaggerPlugin;
import io.javalin.router.exception.HttpResponseExceptionMapper;

/**
 * Covia Venue Server
 * 
 * Contains:
 * - Endpoints for REST API
 * - Javalin HTTP server
 * 
 */
public class VenueServer {
	
	public static Logger log=LoggerFactory.getLogger(VenueServer.class);

	/** POSIX mode for the raw venue seed: readable and writable only by its owner. */
	private static final Set<PosixFilePermission> OWNER_ONLY_KEY_PERMISSIONS =
		PosixFilePermissions.fromString("rw-------");
	
	protected final Config config;

	protected AStore store;
	/** Successor store from an online GC cutover (covia#452): the venue keeps
	 *  using {@link #store} as a view; this is retained only to be cleanly
	 *  closed after it at shutdown. */
	protected EtchStore collectedStore;
	protected Javalin javalin;

	/** The lattice host this venue opened over {@link #store}; it owns persistence */
	protected LatticeHost<Index<Keyword, ACell>> host;

	/** The Covia application this venue runs on {@link #host}. */
	protected CoviaApplication application;

	/**
	 * How often the host's sync worker publishes the application, which bounds
	 * what a process crash loses on an Etch v2 store (PERSISTENCE.md says what v3
	 * keeps). The venue opened the host, so it runs the worker.
	 */
	public static final Duration SYNC_INTERVAL = Duration.ofMillis(100);

	/**
	 * How often the host's flush worker forces its store to disk, which bounds
	 * what a machine crash loses.
	 */
	public static final Duration FLUSH_INTERVAL = Duration.ofSeconds(10);

	/** NodeServer for (future) replication; it does not persist */
	protected NodeServer<Index<Keyword, ACell>> nodeServer;

	protected CoviaWebApp webApp;
	protected Engine engine;

	/** Set when this venue starts releasing its resources, by {@link #close()} or a failed launch. */
	private final java.util.concurrent.atomic.AtomicBoolean closed =
			new java.util.concurrent.atomic.AtomicBoolean(false);

	/** The failure a failed launch closes after, to carry close failures as suppressed; null for a normal close. */
	private volatile Throwable launchFailure;

	/**
	 * Runs {@link #close()}, or a failed launch's cleanup, once; a later caller,
	 * the JVM shutdown hook included, waits until it has finished.
	 */
	private final Shutdown.Once closeOnce = Shutdown.once(() -> closeResources(launchFailure));

	/**
	 * Whether {@link #closeOnce} is registered as a JVM shutdown hook at
	 * {@link Shutdown#SERVICE}: for an Etch store whose contents outlive the
	 * process. Etch closes its file in its own hook at {@link Shutdown#ETCH}, a
	 * later level, so this hook holds it open until the venue's close, wherever
	 * it started, has made its final save. A temporary or in-memory store has
	 * nothing to save, so a venue on one adds no work to the JVM's exit.
	 */
	private final boolean closesOnJvmShutdown;

	protected CoviaAPI api;
	protected MCP mcp;
	protected A2A a2a;
	protected UserAPI userApi;
	protected LoginProviders loginProviders;
	protected covia.venue.auth.OAuthProvider oauthProvider;
	protected VenueAuthenticator authenticator;

	/**
	 * Extra Javalin route registrars contributed by an embedder — e.g. a service
	 * that embeds this venue and exposes additional endpoints alongside the venue
	 * API. Contributed routes are raw Javalin routes by default, regardless of
	 * path. An embedder may opt each endpoint into venue services with
	 * {@link VenueRouteFeature}. Populated only by launch overloads that accept
	 * route registrars; empty by default.
	 */
	protected final List<Consumer<RoutesConfig>> extraRouteRegistrars = new ArrayList<>();

	/** What applies to every WebSocket route; set when the routes are registered. */
	private WebSocketPolicy webSockets;

	/** Per-caller request rate limiter; null when rate limiting is disabled. */
	private RateLimiter rateLimiter;

	public VenueServer(AMap<AString,ACell> config) {
		this(config, null, VenueClock.SYSTEM);
	}

	/**
	 * Assembles a venue around an optional caller-opened store, on the given clock.
	 *
	 * <p>When {@code adoptedStore} is non-null, ownership transfers immediately:
	 * this constructor closes it if construction fails, and {@link #close()} closes
	 * it after a successful launch.</p>
	 */
	private VenueServer(AMap<AString,ACell> config, AStore adoptedStore, VenueClock clock) {
		// Create NodeServer with Covia lattice (local-only, no network port)
		// Launch immediately so restore happens before Engine reads the cursor.
		try {
			// The adopted store is this venue's from here, to close if anything fails
			this.store = adoptedStore;
			this.config = new Config(config);
			requirePortFree(this.config);
			boolean storePreexisted;
			if (adoptedStore != null) {
				// An open store may not be file-backed or correspond to Config.STORE.
				// Persisted root data is the reliable signal that this is a relaunch.
				storePreexisted = this.store.getRootData() != null;
			} else {
				// Whether the persistent store file predates this launch must be
				// captured BEFORE createStore opens (and thereby creates) it —
				// resolveKeyPair uses it to tell a first launch from a relaunch
				// that has lost its identity (#232).
				storePreexisted = storeFileExists(this.config);
				this.store = createStore(this.config);
			}
			AKeyPair keyPair = resolveKeyPair(this.config, storePreexisted);
			this.host = LatticeHost.open(store);
			this.application = host.addApplication(new CoviaApplication(host, clock));
			this.nodeServer = new NodeServer<>(host, NodeConfig.port(-1));
			nodeServer.launch();
			engine = application.mount(keyPair, this.config);
			engine.setStoreControl(new StoreMaintenance());
			// Collects the start-up adapters, so their state migrates with the venue's.
			engine.prepareLaunch();

			LocalVenue localVenue=new LocalVenue(engine);
			webApp=new CoviaWebApp(engine);
			api=new CoviaAPI(localVenue);
			userApi=new UserAPI(localVenue);
			loginProviders=engine.getAuth().getLoginProviders();
			oauthProvider=covia.venue.auth.OAuthProvider.from(engine);
			authenticator=new VenueAuthenticator(engine);

			AMap<AString,ACell> mcpConfig=this.config.getMCPConfig();
			if (mcpConfig!=null) {
				mcp=new MCP(localVenue,mcpConfig);
			}

			AMap<AString,ACell> a2aConfig=this.config.getA2AConfig();
			if (a2aConfig!=null) {
				a2a=new A2A(localVenue,a2aConfig);
			}
		} catch (Throwable e) {
			// An Error too: the caller may still want to open the store.
			// Engine construction is inert; start() owns and rolls back its active
			// resources. close() remains safe here for NEW or failed engines.
			if (engine != null) {
				try {
					engine.close();
				} catch (Throwable closeFailure) {
					recordCloseFailure(e, "Engine close failed", closeFailure);
				}
				engine = null;
			}
			// Roll back the outer server/store resources so the store is not locked.
			if (nodeServer != null) {
				try {
					nodeServer.close();
				} catch (Throwable closeFailure) {
					recordCloseFailure(e, "NodeServer close failed", closeFailure);
				}
				nodeServer = null;
			}
			if (store != null) {
				try {
					store.close();
				} catch (Throwable closeFailure) {
					recordCloseFailure(e, "Store close failed", closeFailure);
				}
				store = null;
			}
			// A typed failure already says what is wrong; only a checked one needs wrapping
			if (e instanceof RuntimeException failure) throw failure;
			if (e instanceof Error error) throw error;
			if (e instanceof IOException io) throw new UncheckedIOException("Failed to create venue engine", io);
			throw new IllegalStateException("Failed to create venue engine", e);
		}

		// Last, once nothing here can fail: from now on close() releases the store.
		// An adopted store may be any file the caller opened, so it counts as kept.
		this.closesOnJvmShutdown = store instanceof EtchStore
			&& (adoptedStore != null || this.config.isPersistentFileStore());
		if (closesOnJvmShutdown) Shutdown.addHook(Shutdown.SERVICE, closeOnce);
	}

	/**
	 * Creates an AStore based on the "store" config value.
	 * <ul>
	 *   <li>{@code "temp"} (default) — temporary Etch store, deleted on exit</li>
	 *   <li>{@code "memory"} — in-memory store, no persistence</li>
	 *   <li>File path — persistent Etch store at that location</li>
	 * </ul>
	 */
	private static AStore createStore(Config config) throws IOException {
		EtchConfig etchConfig = config.getEtchConfig();
		if (config.isEtchGcOnStart() && !config.isPersistentFileStore()) {
			log.info("etch.gc.onStart has no effect: store '{}' is not a persistent file", config.getStore());
		}
		if (etchConfig != null && etchConfig.getCipherMode() != EtchConfig.CipherMode.NONE
				&& "file".equals(String.valueOf(config.getStorageType()))) {
			log.warn("Encrypted Etch store with 'storage.content: file' — asset content bytes "
				+ "are written OUTSIDE the encrypted store as plaintext files. Use lattice "
				+ "content storage for an encrypted vault, or encrypt the content directory "
				+ "separately.");
		}
		if (!config.isStoreConfigured()) {
			log.warn("No 'store' configured — falling back to ephemeral temp Etch store; data will be deleted on JVM exit. Set 'store' to a file path for persistence, or to \"temp\"/\"memory\" to silence this warning.");
			return (etchConfig != null) ? EtchStore.createTemp(etchConfig) : EtchStore.createTemp();
		}
		String storePath = config.getStore();
		if ("memory".equals(storePath)) {
			if (etchConfig != null) {
				// An operator asking for encryption must never silently get an
				// unencrypted (or non-Etch) store.
				throw new ConfigurationException(
					"'etch' configuration requires an Etch store; 'store: memory' is not one");
			}
			log.info("Using in-memory store (no persistence)");
			return new convex.core.store.MemoryStore();
		}
		if ("temp".equals(storePath)) {
			log.info("Using temporary Etch store (deleted on exit)");
			return (etchConfig != null) ? EtchStore.createTemp(etchConfig) : EtchStore.createTemp();
		}
		// Persistent file store
		File f = new File(storePath).getAbsoluteFile();
		f.getParentFile().mkdirs();
		log.info("Using persistent Etch store: {}{}", f,
			(etchConfig != null) ? " (configured Etch policy)" : "");
		EtchStore opened = (etchConfig != null) ? EtchStore.create(f, etchConfig) : EtchStore.create(f);
		try {
			StartupCollection.clearInterrupted(f);
		} catch (IOException e) {
			log.warn("Could not clear what an interrupted collection left beside {}; the next start tries again", f, e);
		}
		if (config.isEtchGcOnStart()) {
			return collectAtStartup(opened, f, etchConfig, config.isEtchGcRetainSuperseded());
		}
		return opened;
	}

	/**
	 * Garbage-collects a freshly opened persistent store before anything holds
	 * a reference into it (covia#451): the one point where collection is
	 * trivially safe, with no {@code RefSoft} bound to the old file yet and no
	 * write in flight, and where the reclaimed space comes back at once.
	 *
	 * <p>What the root reaches is copied into a new file, which then replaces
	 * the store's in one step. Collection is maintenance and never stops a venue
	 * from starting: a failure leaves it on the store as it was, and a crash at
	 * any point leaves a store the next start opens, as it was or collected
	 * (covia#614; CONFIG.md "Garbage collection at startup").</p>
	 *
	 * <p>Embedders that adopt a caller-opened store may run this on it before
	 * {@link #launch(AMap, AStore)}: the same "nothing holds a reference yet"
	 * condition must hold.</p>
	 *
	 * @return the store to run on, open: {@code store} itself when there was
	 *         nothing to collect or the copy failed, otherwise {@code file}
	 *         reopened and {@code store} closed
	 */
	public static EtchStore collectAtStartup(EtchStore store, File file, EtchConfig etchConfig) throws IOException {
		return collectAtStartup(store, file, etchConfig, false);
	}

	/** Startup collection with optional retention of the superseded file. */
	public static EtchStore collectAtStartup(EtchStore store, File file, EtchConfig etchConfig,
			boolean retainSuperseded) throws IOException {
		return new StartupCollection(store, file, etchConfig, retainSuperseded, step -> { }).run();
	}

	/**
	 * Resolves the venue identity keypair from config or key file.
	 * <ol>
	 *   <li>Config {@code "seed"} — a 32-byte hex seed, inline or read from an
	 *       environment variable or file ({@link Config#resolveKeySource})</li>
	 *   <li>Config {@code "keystore"} — PKCS12 keystore in the Convex format (#208);
	 *       any load failure is fatal, never a silent fallback to a generated key</li>
	 *   <li>Key file next to store — auto-persisted on first run</li>
	 *   <li>Generate new — ephemeral (temp store) or saved to key file (persistent store)</li>
	 * </ol>
	 */
	/** True when the config names a persistent store whose file already exists. */
	private static boolean storeFileExists(Config config) {
		String storePath = config.getStore();
		if (storePath == null || "temp".equals(storePath) || "memory".equals(storePath)) return false;
		return Files.exists(Path.of(storePath));
	}

	private static AKeyPair resolveKeyPair(Config config, boolean storePreexisted) throws IOException {
		// 1. Explicit seed in config
		String seedHex = config.getSeed();
		if (seedHex != null) {
			AKeyPair kp = AKeyPair.create(Blob.fromHex(seedHex));
			log.info("Using venue identity from config seed: {}", kp.getAccountKey());
			return kp;
		}

		// 2. Keystore block in config
		AMap<AString, ACell> ksConfig = config.getKeystore();
		if (ksConfig != null) {
			AKeyPair kp = loadFromKeystore(ksConfig);
			log.info("Using venue identity from keystore: {}", kp.getAccountKey());
			return kp;
		}

		// 3. Key file next to store (only for persistent stores)
		String storePath = config.getStore();
		if (!"temp".equals(storePath) && !"memory".equals(storePath)) {
			Path keyFile = Path.of(storePath).resolveSibling("venue.key");
			if (Files.exists(keyFile)) {
				restrictVenueKeyPermissions(keyFile);
				warnIfPlaintextKeyBesideEncryptedStore(config, keyFile);
				String hex = Files.readString(keyFile).trim();
				AKeyPair kp = AKeyPair.create(Blob.fromHex(hex));
				log.info("Using venue identity from key file: {}", kp.getAccountKey());
				return kp;
			}

			// 4. Pre-existing store but no identity source — a CONFIG ERROR
			// (#232). Silently minting a fresh DID would orphan every client's
			// state: logins, agents and secrets all bind to the venue identity.
			if (storePreexisted) {
				throw new ConfigurationException(
					"Venue store " + storePath + " exists but no venue identity is configured: "
					+ "no 'seed', no 'keystore', and no venue.key beside the store. Restore "
					+ keyFile + " or configure the original seed/keystore. To deliberately "
					+ "start a fresh venue, delete or move the store file.");
			}

			// First launch of a new persistent store: generate and save.
			AKeyPair kp = AKeyPair.generate();
			writeVenueKey(keyFile, kp.getSeed().toHexString());
			warnIfPlaintextKeyBesideEncryptedStore(config, keyFile);
			log.info("Generated venue identity (saved to {}): {}", keyFile, kp.getAccountKey());
			return kp;
		}

		// Ephemeral store — generate without saving. Intended behaviour (#208):
		// a stable identity is something the operator pins explicitly (seed or
		// keystore); a throwaway venue gets a throwaway DID.
		AKeyPair kp = AKeyPair.generate();
		log.info("Generated ephemeral venue identity: {}", kp.getAccountKey());
		return kp;
	}

	/**
	 * An encrypted Etch store with a plaintext {@code venue.key} beside it
	 * protects the data but hands the venue <b>identity</b> to anyone holding
	 * the disk — an inconsistent threat posture. Call it out so the operator
	 * moves the identity seed to config/env or a keystore.
	 */
	private static void warnIfPlaintextKeyBesideEncryptedStore(Config config, Path keyFile) {
		EtchConfig ec = config.getEtchConfig();
		if (ec != null && ec.getCipherMode() != EtchConfig.CipherMode.NONE) {
			log.warn("Venue identity seed sits in plaintext at {} beside an ENCRYPTED Etch store — "
				+ "disk theft still yields the venue identity. Prefer 'seed' (from a file or "
				+ "environment variable kept off this disk) or a 'keystore', and remove the key file.", keyFile);
		}
	}

	/** Creates a raw venue seed with owner-only POSIX permissions from birth. */
	private static void writeVenueKey(Path keyFile, String seedHex) throws IOException {
		Path parent = keyFile.getParent();
		if (parent != null) Files.createDirectories(parent);
		try {
			Files.createFile(keyFile,
				PosixFilePermissions.asFileAttribute(OWNER_ONLY_KEY_PERMISSIONS));
		} catch (UnsupportedOperationException e) {
			// Windows and other non-POSIX filesystems use their inherited ACLs.
			Files.createFile(keyFile);
		}
		Files.writeString(keyFile, seedHex, StandardOpenOption.WRITE);
		restrictVenueKeyPermissions(keyFile);
	}

	/**
	 * Repairs existing raw key files on every launch. Permission repair is
	 * best-effort so an unsupported filesystem or ACL policy cannot strand an
	 * existing venue identity; failures are actionable in the operator log.
	 */
	private static void restrictVenueKeyPermissions(Path keyFile) {
		try {
			Files.setPosixFilePermissions(keyFile, OWNER_ONLY_KEY_PERMISSIONS);
		} catch (UnsupportedOperationException e) {
			// Expected on Windows and other non-POSIX filesystems.
		} catch (IOException | SecurityException e) {
			log.warn("Could not restrict venue identity key {} to owner-only access; "
				+ "secure this file manually: {}", keyFile, e.getMessage());
		}
	}

	/** Default keystore path — the Convex CLI keyring, so venue keys can be
	 *  managed with {@code convex key generate/list/export}. */
	static final String DEFAULT_KEYSTORE_PATH = "~/.convex/keystore.pfx";

	/**
	 * Loads the venue keypair from a PKCS12 keystore per the config block
	 * (see {@link Config#KEYSTORE}). Every failure is fatal with a message
	 * naming the missing piece — a venue must never silently boot with a
	 * different identity than the operator configured (#208).
	 */
	static AKeyPair loadFromKeystore(AMap<AString, ACell> ks) {
		String path = stringField(ks, "path");
		if (path == null) path = envOr("CONVEX_KEYSTORE", DEFAULT_KEYSTORE_PATH);
		String alias = stringField(ks, "alias");
		if (alias == null) throw new ConfigurationException(
			"keystore config requires an 'alias' naming the venue key entry"
			+ " (Convex convention: the hex public key — see 'convex key list')");
		String storepass = stringField(ks, "storepass");
		if (storepass == null) storepass = System.getenv("CONVEX_KEYSTORE_PASSWORD");
		if (storepass == null) throw new ConfigurationException(
			"keystore integrity password not found — set 'storepass' in the keystore"
			+ " config block or the CONVEX_KEYSTORE_PASSWORD environment variable");
		String keypass = stringField(ks, "keypass");
		if (keypass == null) keypass = System.getenv("CONVEX_KEY_PASSWORD");
		if (keypass == null) throw new ConfigurationException(
			"key entry password not found — set 'keypass' in the keystore config"
			+ " block or the CONVEX_KEY_PASSWORD environment variable");

		File file = FileUtils.getFile(path);
		if (!file.exists()) throw new ConfigurationException(
			"keystore file not found: " + file + " — create keys with 'convex key generate'"
			+ " or point 'path' (or CONVEX_KEYSTORE) at an existing PKCS12 keystore");
		try {
			java.security.KeyStore store = PFXTools.loadStore(file, storepass.toCharArray());
			AKeyPair kp = PFXTools.getKeyPair(store, alias, keypass.toCharArray());
			if (kp == null) throw new ConfigurationException(
				"keystore " + file + " has no key entry for alias '" + alias + "'");
			return kp;
		} catch (ConfigurationException e) {
			throw e;
		} catch (Exception e) {
			throw new ConfigurationException(
				"failed to load venue key '" + alias + "' from keystore " + file
				+ ": " + e.getMessage(), e);
		}
	}

	/** Reads an optional string field from a config sub-map. */
	private static String stringField(AMap<AString, ACell> map, String key) {
		AString v = RT.ensureString(map.get(Strings.intern(key)));
		return (v != null) ? v.toString() : null;
	}

	/** Environment variable value, or the default when unset/blank. */
	private static String envOr(String name, String dflt) {
		String v = System.getenv(name);
		return (v != null && !v.isBlank()) ? v : dflt;
	}

	/**
	 * Launch a Venue server with the specified config.
	 * @param config Config, or null for default test config.
	 * @return Launched Venue Server instance
	 */
	public static VenueServer launch(AMap<AString,ACell> config) {
		return launchInternal(config, null, null, null);
	}

	/**
	 * Launches a venue using a caller-opened store instead of opening the store
	 * named by {@link Config#STORE}.
	 *
	 * <p>Ownership transfers at method entry. The venue closes the store on
	 * normal {@link #close()} and on every construction or launch failure. The
	 * remaining config, including venue identity resolution, is unchanged;
	 * embedders should normally provide the recovered identity via
	 * {@code seed} or {@code keystore}.</p>
	 *
	 * @param config Config, or null for default test config.
	 * @param store Open store to adopt; must not be null.
	 * @return Launched Venue Server instance.
	 */
	public static VenueServer launch(AMap<AString,ACell> config, AStore store) {
		return launchInternal(config, Objects.requireNonNull(store, "store"), null, null);
	}

	/**
	 * Launches a venue with both a caller-opened store and embedder routes.
	 * Store ownership follows {@link #launch(AMap, AStore)}.
	 *
	 * @param config Config, or null for default test config.
	 * @param store Open store to adopt; must not be null.
	 * @param extraRoutes Additional route registrars, or null/empty for none.
	 * @return Launched Venue Server instance.
	 */
	public static VenueServer launch(AMap<AString,ACell> config, AStore store,
			List<Consumer<RoutesConfig>> extraRoutes) {
		return launchInternal(config, Objects.requireNonNull(store, "store"), extraRoutes, null);
	}

	/**
	 * Launch a Venue server, optionally with extra Javalin route registrars
	 * contributed by an embedder. Each registrar is invoked at server-build time
	 * (Javalin 7 requires routes at create time). Contributed routes receive no
	 * implicit Covia policy based on their URL. Add {@link VenueRouteFeature}
	 * roles to an endpoint to opt into verified identity, venue-user admission,
	 * rate limiting, or post-request lattice sync. A filter that admits or
	 * refuses requests keys on the route a request matched, never on
	 * {@code ctx.path()} (venue/docs/EMBEDDING.md, Routes).
	 *
	 * <pre>{@code
	 * VenueServer.launch(config, List.of(routes ->
	 *     routes.get("/api/product/me", handler,
	 *         VenueRouteFeature.AUTHENTICATED_IDENTITY)));
	 * }</pre>
	 *
	 * Adapter/module installation, catalog materialisation, secret provisioning,
	 * and recovery all complete before the HTTP listener is published. Any
	 * failure closes the partially assembled server in reverse ownership order.
	 *
	 * @param config Config, or null for default test config.
	 * @param extraRoutes Additional route registrars, or null/empty for none.
	 * @return Launched Venue Server instance
	 */
	public static VenueServer launch(AMap<AString,ACell> config, List<Consumer<RoutesConfig>> extraRoutes) {
		return launchInternal(config, null, extraRoutes, null);
	}

	/**
	 * Launches with an asynchronous pre-start hook. The hook receives a prepared
	 * Engine with built-in and configured module adapters installed and published.
	 * Configured secrets and available configured MCP tools are provisioned first.
	 * It may bind a backend, register adapters, invoke installed operations, and
	 * return a chain of asynchronous setup actions. Its stage must complete before recovery,
	 * background workers and the HTTP listener. Null means no hook.
	 * The full hook requirements are defined by {@link Engine#launch(Function)}:
	 * return a non-null stage covering all prerequisites. Explicitly invoked Jobs
	 * execute immediately; do not activate workers or wait for operations requiring
	 * running workers or schedules from this hook. Application
	 * adapters must defer autonomous workers to {@link covia.adapter.AAdapter#start()}.
	 * Recovered work may execute as soon as the hook completes.
	 *
	 * <p>This method waits for readiness. Use {@link #launchAsync(AMap, List, Function)}
	 * to compose readiness without blocking the calling thread.</p>
	 */
	public static VenueServer launch(AMap<AString,ACell> config,
			List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart) {
		return launchInternal(config, null, extraRoutes, beforeStart);
	}

	/**
	 * Pre-start-hook variant with the store ownership of {@link #launch(AMap, AStore)}.
	 * @see #launch(AMap, List, Function)
	 */
	public static VenueServer launch(AMap<AString,ACell> config, AStore store,
			List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart) {
		return launchInternal(config, Objects.requireNonNull(store, "store"), extraRoutes, beforeStart);
	}

	/**
	 * Launches on a clock of the caller's choosing instead of the system clock.
	 * The hook and routes are as for {@link #launch(AMap, List, Function)}.
	 *
	 * @param config Config, or null for default test config.
	 * @param store Open store to adopt, with the ownership of {@link #launch(AMap, AStore)},
	 *        or null to open the store the config names.
	 * @param extraRoutes Additional route registrars, or null/empty for none.
	 * @param beforeStart Pre-start hook, or null for none.
	 * @param clock The venue's time; must not be null.
	 * @return Launched Venue Server instance.
	 */
	public static VenueServer launch(AMap<AString,ACell> config, AStore store,
			List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart, VenueClock clock) {
		return launch(config, store, extraRoutes, beforeStart, clock, null);
	}

	/**
	 * Launches with an MCP server of the caller's choosing in place of the
	 * venue's own. The rest is as for
	 * {@link #launch(AMap, AStore, List, Function, VenueClock)}.
	 *
	 * @param mcp Makes what serves {@code /mcp}: a subclass of {@link MCP}, as
	 *        EMBEDDING.md describes, or null for the venue's own. Called once, before
	 *        adapters are installed, when the config has an {@code mcp} block.
	 * @return Launched Venue Server instance.
	 */
	public static VenueServer launch(AMap<AString,ACell> config, AStore store,
			List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart, VenueClock clock,
			Function<Engine, ? extends MCP> mcp) {
		return launchInternal(config, store, extraRoutes, beforeStart, null, Objects.requireNonNull(clock, "clock"), mcp);
	}

	/** Launches on a thread of its own; completes when the venue is serving requests. */
	public static CompletableFuture<VenueServer> launchAsync(AMap<AString,ACell> config) {
		return launchAsync(config, List.of(), null);
	}

	/**
	 * Asynchronously assembles and activates a venue. Actions that must precede
	 * live work belong in {@code beforeStart}; continuations of the returned
	 * future observe an already-live venue. Failure closes acquired resources
	 * before exceptional completion. Cancellation releases a pending hook wait
	 * and closes the partially assembled server after the current synchronous
	 * startup step; it does not cancel the hook's own stage. The hook has the
	 * requirements of {@link Engine#launch(Function)}. The future completes only
	 * after Engine readiness and HTTP listener startup; cancellation does not
	 * indicate cleanup has finished and does not roll back work already executed.
	 */
	public static CompletableFuture<VenueServer> launchAsync(AMap<AString,ACell> config,
			List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart) {
		return launchAsyncInternal(config, null, extraRoutes, beforeStart, VenueClock.SYSTEM, null);
	}

	/**
	 * Async launch adopting a store, with the ownership of {@link #launch(AMap, AStore)}.
	 * @see #launchAsync(AMap, List, Function)
	 */
	public static CompletableFuture<VenueServer> launchAsync(AMap<AString,ACell> config, AStore store,
			List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart) {
		return launchAsyncInternal(config, Objects.requireNonNull(store, "store"), extraRoutes, beforeStart, VenueClock.SYSTEM, null);
	}

	/**
	 * Async launch with everything a caller may choose, as
	 * {@link #launch(AMap, AStore, List, Function, VenueClock, Function)}.
	 * @see #launchAsync(AMap, List, Function)
	 */
	public static CompletableFuture<VenueServer> launchAsync(AMap<AString,ACell> config, AStore store,
			List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart, VenueClock clock,
			Function<Engine, ? extends MCP> mcp) {
		return launchAsyncInternal(config, store, extraRoutes, beforeStart, Objects.requireNonNull(clock, "clock"), mcp);
	}

	private static CompletableFuture<VenueServer> launchAsyncInternal(AMap<AString,ACell> config,
			AStore adoptedStore, List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart, VenueClock clock,
			Function<Engine, ? extends MCP> mcp) {
		CompletableFuture<VenueServer> ready = new CompletableFuture<>();
		CompletableFuture<Void> cancelled = new CompletableFuture<>();
		// A platform thread: start-up logs inside the engine's monitors, where on Java
		// 21 to 23 virtual threads waiting on the log keep their carriers.
		Thread startup = Thread.ofPlatform().daemon().name("venue-startup").unstarted(() -> {
			try {
				VenueServer server = launchInternal(config, adoptedStore, extraRoutes, beforeStart, cancelled, clock, mcp);
				// Cancellation can race the final listener start. Never orphan a server.
				if (!ready.complete(server)) server.close();
			} catch (Throwable failure) {
				ready.completeExceptionally(failure);
			}
		});
		ready.whenComplete((server, failure) -> {
			// Never interrupt a store read/write: Java interruptible channels can
			// close underneath Etch and leave the store dirty during cleanup.
			if (ready.isCancelled()) cancelled.completeExceptionally(new CancellationException());
		});
		startup.start();
		return ready;
	}

	private static VenueServer launchInternal(AMap<AString,ACell> config,
			AStore adoptedStore, List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart) {
		return launchInternal(config, adoptedStore, extraRoutes, beforeStart, null, VenueClock.SYSTEM, null);
	}

	private static VenueServer launchInternal(AMap<AString,ACell> config,
			AStore adoptedStore, List<Consumer<RoutesConfig>> extraRoutes,
			Function<Engine, ? extends CompletionStage<?>> beforeStart,
			CompletableFuture<?> cancelled, VenueClock clock, Function<Engine, ? extends MCP> mcp) {
		if (config==null) {
			config=Maps.of(
					Fields.NAME,"Test Venue",
					Fields.DESCRIPTION,"Unconfigured test venue",
					Strings.create("port"),null, // This uses default (find a port)
					Config.STORE,Strings.create("temp"), // explicit temp — silences unconfigured-store warning
					Fields.MCP,Maps.of(),
					Fields.A2A,Maps.of(),
					Config.AUTH,Maps.of(
						Config.PUBLIC,Maps.of(Config.ENABLED,true)
					)
			);
		}

		VenueServer server = null;
		try {
			server = new VenueServer(config, adoptedStore, clock);
			checkCancellation(cancelled);
			if (extraRoutes != null) server.extraRouteRegistrars.addAll(extraRoutes);
			if (mcp != null && server.mcp != null) server.mcp = Objects.requireNonNull(mcp.apply(server.engine), "mcp");

			// Complete every fallible bootstrap phase before publishing an HTTP
			// listener. A caller must never observe a half-populated venue.
			server.bootstrap(beforeStart, cancelled);
			checkCancellation(cancelled);
			server.start();
			return server;
		} catch (RuntimeException | Error failure) {
			boolean interrupted = Thread.interrupted();
			try {
				if (server != null) server.closeAfterFailedLaunch(failure);
			} finally {
				if (interrupted) Thread.currentThread().interrupt();
			}
			throw failure;
		}
	}

	private static void checkCancellation(CompletableFuture<?> cancelled) {
		if (cancelled != null && cancelled.isDone()) throw new CancellationException();
	}

	/** A venue whose port cannot be listened on: the address, then why. */
	public static final String PORT_UNAVAILABLE = "Cannot listen on %s: %s";

	/**
	 * Refuses a port the HTTP server could not listen on. Checked before the
	 * store is opened, so before its upgrade and before jobs, agents and adapters
	 * resume work that a launch failing at the listener would cut short. The port
	 * is let go again: the server takes it once the venue is ready to answer.
	 */
	private static void requirePortFree(Config config) {
		int port = config.getPort();
		if (config.hasExplicitBindList()) {
			// Even an ephemeral port needs each explicitly listed interface to exist.
			for (String address : config.getBindAddresses()) requirePortFree(address, port);
		} else if (port != 0) {
			requirePortFree(config.getBindAddress(), port);
		}
	}

	private static void requirePortFree(String bindAddress, int port) {
		try (ServerSocketChannel probe = ServerSocketChannel.open()) {
			probe.socket().setReuseAddress(true); // as Jetty's connector does
			probe.bind((bindAddress != null) ? new InetSocketAddress(bindAddress, port) : new InetSocketAddress(port));
		} catch (IOException | RuntimeException e) {
			// Unchecked for an address that does not resolve or is of a kind this machine lacks
			throw unavailable(bindAddress, port, e);
		}
	}

	private static JavalinBindException unavailable(String host, int port, Exception cause) {
		String address = (host != null) ? host + " port " + port : "port " + port;
		String reason = (cause.getMessage() != null) ? cause.getMessage() : cause.getClass().getSimpleName();
		return new JavalinBindException(PORT_UNAVAILABLE.formatted(address, reason), cause);
	}

	/** Complete durable/runtime bootstrap before the server becomes reachable. */
	private void bootstrap(Function<Engine, ? extends CompletionStage<?>> beforeStart,
			CompletableFuture<?> cancelled) {
		try {
			engine.launch(prepared -> {
				checkCancellation(cancelled);
				CompletableFuture<?> hook = beforeStart == null ? CompletableFuture.completedFuture(null)
					: Objects.requireNonNull(beforeStart.apply(prepared), "beforeStart stage").toCompletableFuture();
				return cancelled == null ? hook : CompletableFuture.anyOf(hook, cancelled);
			});
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
		startHostWorkers();
	}

	/**
	 * Starts the host's sync and flush workers once the venue is running: the
	 * venue opened the host, so it decides when state is published and saved.
	 * Closing the host stops them. Each reports its first failure.
	 */
	private void startHostWorkers() {
		// publish, not sync: persisting each venue's copy follows the host's save,
		// a step the worker does not offer. The worker's own host sync then repeats
		// with nothing new.
		host.autoSync(SYNC_INTERVAL, application::publish).failure()
			.thenAccept(e -> log.error("Venue persistence: the host's sync worker failed", e));
		host.autoFlush(FLUSH_INTERVAL).failure()
			.thenAccept(e -> log.error("Venue persistence: the host's flush worker failed", e));
	}

	/**
	 * Held while the HTTP server starts. Not {@code synchronized}: Jetty waits for
	 * selectors that run on virtual threads, and on Java 21 to 23 a virtual thread
	 * waiting inside a monitor keeps its carrier, which may leave none for them.
	 */
	private final ReentrantLock startLock = new ReentrantLock();

	/**
	 * Start app with default port
	 */
	public void start() {
		int port = config.getPort();
		startLock.lock();
		try {
			start(port);
		} finally {
			startLock.unlock();
		}
	}

	
	/**
	 * Start app with specific port. The caller holds {@link #startLock}.
	 */
	private void start(Integer port) {
		if (javalin!=null) {
			javalin.stop();
			javalin=null;
		}

		javalin=buildApp();
		try {
			engine.start();
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
		start(javalin,port);
		log.info("Venue server started on port: "+javalin.port());
		// One line an operator can check a deployment's posture from (#537).
		Config.HostPolicy hosts = config.getHostPolicy();
		log.info("Posture: bind {}, public access {}, CORS {}, hosts {}, security headers {}, rate limit {}, trusted proxies {}",
			config.getBindAddresses().isEmpty() ? "0.0.0.0 (all interfaces)" : String.join(", ", config.getBindAddresses()),
			config.isPublicAccess() ? "on" : "off",
			describe(config.getCorsPolicy()),
			hosts.enforced() ? "IP literals, localhost, " + String.join(", ", hosts.names()) : "any",
			config.isSecurityHeaders() ? "on" : "off",
			config.isRateLimitEnabled() ? "on" : "off",
			config.getTrustedProxies());
	}

	private static String describe(Config.CorsPolicy cors) {
		if (!cors.enabled()) return "off";
		if (cors.anyOrigin()) return "* (any origin)";
		StringBuilder sb = new StringBuilder();
		if (cors.loopback()) sb.append("loopback");
		for (String origin : cors.origins()) {
			if (sb.length() > 0) sb.append(", ");
			sb.append(origin);
		}
		return sb.length() > 0 ? sb.toString() : "none";
	}
	
	/**
	 * Get the actual port the server is listening on.
	 * Useful when launched with port 0 (ephemeral port).
	 * @return Bound port number
	 */
	public int port() {
		return javalin.port();
	}

	/**
	 * Get the Engine instance for this venue server
	 * @return Engine instance
	 */
	public Engine getEngine() {
		return engine;
	}

	/**
	 * The lattice host this venue opened over its store, or null once closed.
	 * The venue closes it in {@link #close()}. An embedder may checkpoint it,
	 * for example before acknowledging work that must be durable, but must not
	 * close it.
	 */
	public LatticeHost<Index<Keyword, ACell>> getHost() {
		return host;
	}

	/**
	 * Returns the venue's public credential authentication service. Embedders may
	 * use it from contributed Javalin routes, including routes carrying tokens in
	 * headers other than {@code Authorization}.
	 */
	public VenueAuthenticator authenticator() {
		return authenticator;
	}

	public AStore getStore() {
		return store;
	}

	
	/**
	 * Mounts DLFS WebDAV routes when WebDAV is enabled in config.
	 * Creates a DLFSDriveManager that delegates to the DLFS adapter's
	 * lattice-backed drives.
	 *
	 * <p>Routes are registered at server-create time (Javalin 7 requires this),
	 * but the {@code dlfs} adapter is registered later by {@code addDemoAssets}.
	 * The manager therefore resolves the adapter <em>lazily per request</em>; a
	 * request that arrives before the adapter exists simply yields no drive.</p>
	 */
	private void mountDLFSWebDAV(RoutesConfig routes) {
		if (!config.isWebDAVEnabled()) return;

		// WebDAV opens trusted storage handles directly. The venue mounts no
		// request grant checks here. Operators control access in front of /dlfs/.
		// Unauthenticated requests use the venue's public DID (must match
		// AuthMiddleware's ":public" suffix so WebDAV and REST share a drive).
		String publicDID = engine.publicPrincipal().toString();
		// The adapter opens the live owner mount on demand. Keep the manager's
		// anonymous registry empty so startup and reads never mint a DLFS key.
		DLFSDriveManager webdavManager = new DLFSDriveManager(DLFSDrives.create()) {
			private String resolveIdentity(String identity) {
				return (identity != null) ? identity : publicDID;
			}

			// Opens an existing drive only: a missing one is null, which WebDAV
			// answers with 404. MKCOL on the drive creates it.
			@Override
			public java.nio.file.FileSystem getDrive(String identity, String driveName) {
				DLFSAdapter dlfs = (DLFSAdapter) engine.getAdapter("dlfs");
				if (dlfs == null) return null; // adapter not registered (yet)
				try {
					return dlfs.getDriveForIdentity(resolveIdentity(identity), driveName);
				} catch (Exception e) {
					// A real DLFS failure is not the same as "no such drive" — the
					// WebDAV FileSystem contract forces a null return either way,
					// but log at warn so the operator can tell them apart (#174).
					// Surfacing a 5xx to the WebDAV client needs convex-dlfs support.
					log.warn("WebDAV drive access failed for {}: {}", driveName, e.toString());
					return null;
				}
			}

			@Override
			public boolean createDrive(String identity, String driveName) {
				DLFSAdapter dlfs = (DLFSAdapter) engine.getAdapter("dlfs");
				if (dlfs == null) return false; // adapter not registered (yet)
				try {
					return dlfs.createDriveForIdentity(resolveIdentity(identity), driveName);
				} catch (Exception e) {
					log.warn("WebDAV drive creation failed for {}: {}", driveName, e.toString());
					return false;
				}
			}
		};

		DLFSWebDAV webdav = new DLFSWebDAV(webdavManager);
		webdav.addRoutes(routes);
		// WebDAV serves stored files as this origin, like the content endpoints,
		// so the same nosniff default applies, scoped to the venue's own mount.
		routes.after(Config.WEBDAV_PATH + "*", ctx -> SecurityHeaders.content(ctx, config));

		log.info("DLFS WebDAV mounted at {}", Config.WEBDAV_PATH);
	}

	private void addAPIRoutes(RoutesConfig routes) {
		WebhookRoutes.addRoutes(routes, engine);
		RelayRoutes.addRoutes(routes, engine);
		api.addRoutes(routes);
		userApi.addRoutes(routes);
		webApp.addRoutes(routes);
		if (mcp!=null) mcp.addRoutes(routes);
		if (a2a!=null) {
			a2a.addRoutes(routes);
		} else {
			// A2A is opt-in (it needs an `a2a` config block). When it's absent,
			// answer the two well-known A2A routes with a helpful hint instead of
			// the generic catch-all 404, so a developer knows the fix is a config
			// addition, not a wrong URL (#179).
			routes.get("/.well-known/agent-card.json", VenueServer::a2aNotConfigured);
			routes.post("/a2a", VenueServer::a2aNotConfigured,
				VenueRouteFeature.COVIA_A2A);
		}
		// Embedder-contributed routes (see extraRouteRegistrars). Registered last;
		// URL placement never opts a route into Covia middleware.
		for (Consumer<RoutesConfig> r : extraRouteRegistrars) r.accept(routes);
	}

	/**
	 * Fallback handler for the well-known A2A routes when no {@code a2a} config
	 * block is present. Returns a 501 with a hint pointing at the missing config,
	 * so the endpoints are self-describing rather than an indistinguishable 404 (#179).
	 */
	private static void a2aNotConfigured(io.javalin.http.Context ctx) {
		ctx.status(501);
		ctx.header("Content-Type", "application/json");
		ctx.result("{\"error\":\"A2A is not configured on this venue\","
				+ "\"hint\":\"Add an \\\"a2a\\\" block with \\\"defaultChatOp\\\" to the venue config "
				+ "to enable the A2A protocol endpoints (POST /a2a and GET /.well-known/agent-card.json).\"}");
	}
	

	private void start(Javalin app, Integer port) {
		org.eclipse.jetty.server.Server jettyServer=app.jettyServer().server();
		setupJettyServer(jettyServer,port);
		app.start();
		// Only the legacy single-address setting adds an optional listener.
		if (!config.hasExplicitBindList()) addSecondLoopbackConnector(jettyServer);
	}

	protected void setupJettyServer(org.eclipse.jetty.server.Server jettyServer, Integer port) {
		if (port==null) port=8080;
		List<String> addresses = config.getBindAddresses();
		if (addresses.size() <= 1) {
			addListener(jettyServer, config.getBindAddress(), port);
			return;
		}

		// Jetty opens sockets separately from starting the acceptors. Reserve all of
		// them before serving requests, sharing the first socket's ephemeral port.
		List<ServerConnector> listeners = new ArrayList<>();
		for (String address : addresses) {
			try {
				ServerConnector listener = addListener(jettyServer, address, port);
				listeners.add(listener);
				listener.open();
				port = listener.getLocalPort();
			} catch (IOException | RuntimeException failure) {
				listeners.forEach(ServerConnector::close);
				throw unavailable(address, port, failure);
			}
		}
	}

	private ServerConnector addListener(org.eclipse.jetty.server.Server server, String host, int port) {
		ServerConnector connector = buildConnector(server);
		connector.setHost(host);
		connector.setPort(port);
		server.addConnector(connector);
		return connector;
	}

	/**
	 * Builds an HTTP connector with the venue's connector policy.
	 *
	 * <p>URI compliance: encoded path separators (%2F) are allowed — and ONLY
	 * that (#153). Catalog operation names contain slashes (e.g.
	 * "v/ops/jvm/string-concat") and are percent-encoded into a single path
	 * segment by VenueHTTP.getOperationId — the GET /api/v1/operations/{name}
	 * contract. Jetty 12's default UriCompliance rejects %2F as an "ambiguous
	 * path separator" (400). AMBIGUOUS_PATH_ENCODING (encoded dots, %2e → the
	 * `../` path-traversal surface) is deliberately NOT enabled: no route
	 * needs it, so enabling it would only widen the attack surface.</p>
	 *
	 * <p>Acceptor/selector threads are sized explicitly. Jetty defaults
	 * selectors to cores/2, which is wrong here: handlers run on virtual
	 * threads, so the selectors only pump non-blocking I/O — the default
	 * exploded the platform-thread count when many venues share a JVM. See
	 * Config.DEFAULT_HTTP_SELECTORS. The accept queue is deeper than the
	 * Jetty default (50) so connection bursts queue rather than refuse.</p>
	 */
	private ServerConnector buildConnector(org.eclipse.jetty.server.Server jettyServer) {
		HttpConfiguration httpConfig = new HttpConfiguration();
		httpConfig.setUriCompliance(UriCompliance.from(
			"DEFAULT,AMBIGUOUS_PATH_SEPARATOR"));
		ServerConnector connector = new ServerConnector(jettyServer,
			config.getHttpAcceptors(), config.getHttpSelectors(),
			new HttpConnectionFactory(httpConfig));
		connector.setAcceptQueueSize(config.getAcceptQueueSize());
		return connector;
	}

	/**
	 * A loopback bind serves BOTH loopback protocols (#231): a venue bound to
	 * 127.0.0.1 answers ::1 too (and vice versa), so browsers that resolve
	 * {@code localhost} to the other family don't hang on connect (no
	 * listener, no RST). Added AFTER start on the actual bound port (so
	 * ephemeral port 0 mirrors correctly) and strictly best-effort — a
	 * machine without the second protocol keeps its venue.
	 */
	private void addSecondLoopbackConnector(org.eclipse.jetty.server.Server jettyServer) {
		String bindAddress = config.getBindAddress();
		if (bindAddress == null || !isLoopback(bindAddress)) return;
		String other = bindAddress.contains(":") ? "127.0.0.1" : "::1";
		try {
			int actualPort = ((ServerConnector) jettyServer.getConnectors()[0]).getLocalPort();
			ServerConnector second = addListener(jettyServer, other, actualPort);
			second.start();
			log.info("Loopback bind also listening on {}:{}", other, actualPort);
		} catch (Exception e) {
			log.warn("Second loopback connector ({}) unavailable: {}", other, e.getMessage());
		}
	}

	private static boolean isLoopback(String host) {
		try {
			return java.net.InetAddress.getByName(host).isLoopbackAddress();
		} catch (Exception e) {
			return false;
		}
	}

	/** Request ids and the optional access log (covia#538). */
	private RequestLog requestLog;

	private Javalin buildApp() {
		String venueName = (this.config.getHostname() != null)
			? this.config.getHostname() : String.valueOf(engine.getDIDString());
		requestLog = new RequestLog(this.config.getTrustedProxies(), venueName);
		final boolean logAccess = this.config.isAccessLogging();
		webSockets = new WebSocketPolicy(this.config);
		Javalin app = Javalin.create(config -> {
			addOpenApiPlugins(config);
			// Runs after every request whatever its outcome: writes the access
			// line when logging.access is on, and always clears the request id.
			config.requestLogger.http((ctx, ms) -> requestLog.end(ctx, ms, logAccess));
			config.requestLogger.ws(ws -> ws.onUpgrade((ctx, ms) -> requestLog.end(ctx, ms, logAccess)));

			config.staticFiles.add(staticFiles -> {
				staticFiles.hostedPath = "/";
				staticFiles.location = Location.CLASSPATH; // Specify resources from classpath
				staticFiles.directory = "/covia/pub"; // Resource location in classpath
				staticFiles.aliasCheck = null; // you can configure this to enable symlinks (=
												// ContextHandler.ApproveAliases())
				staticFiles.skipFileFunction = req -> false; // you can use this to skip certain files in the dir, based
																// on the HttpServletRequest
			});
			
			config.concurrency.useVirtualThreads=true;

			// Raise HTTP body size limit (default 1 MB is too low for vault uploads).
			config.http.maxRequestSize = 10_000_000L;

			// Disable Jetty's session housekeeper thread. Covia is fully
			// stateless — auth is JWT bearer token per request, no code
			// anywhere calls getSession() or stores session attributes. By
			// default Jetty installs a Session-HouseKeeper thread (non-daemon)
			// to scavenge an empty session store, which kept the test JVM
			// alive for ~5s after the last test completed.
			//
			// We can't simply setSessionHandler(null) — Jetty NPEs. Instead
			// we install a custom SessionIdManager whose HouseKeeper has
			// interval=0, which disables scheduling so no thread is created.
			// Jetty 12 dropped Server.setSessionIdManager: register it as a
			// server bean instead — the SessionHandler resolves its manager
			// from the server beans at startup, so ours (no scavenge thread)
			// wins over the lazily-created default.
			config.jetty.modifyServer(server -> {
				try {
					org.eclipse.jetty.session.DefaultSessionIdManager idMgr =
						new org.eclipse.jetty.session.DefaultSessionIdManager(server);
					org.eclipse.jetty.session.HouseKeeper hk =
						new org.eclipse.jetty.session.HouseKeeper();
					hk.setIntervalSec(0); // disabled — no scavenge thread
					idMgr.setSessionHouseKeeper(hk);
					server.addBean(idMgr);
				} catch (Exception e) {
					log.warn("Failed to disable Jetty session housekeeper", e);
				}
			});

			// Javalin 7: every handler (routes, before/after filters, exception
			// mappers) must be registered via config.routes at create time —
			// the Javalin instance no longer exposes per-verb registration.
			addHandlers(config.routes);
		});

		return app;
	}

	/**
	 * Registers all HTTP handlers on the routes configuration: exception
	 * mappers, CORS preflight/after filters, the lattice-sync after filters,
	 * auth middleware, and the login / API / WebDAV routes.
	 */
	private void addHandlers(RoutesConfig routes) {
		final Config.CorsPolicy corsPolicy = this.config.getCorsPolicy();
		final boolean allowPrivateNetwork = this.config.isAllowPrivateNetwork();
		final Config.HostPolicy hostPolicy = this.config.getHostPolicy();

		// First, so every later handler and log line sees the request's id.
		routes.before(requestLog::begin);
		WebSocketPolicy.before(routes, requestLog::begin);

		// Before CORS and every route: a DNS-rebinding page's requests are
		// same-origin, so CORS never sees them; only the name they carry
		// gives them away (security#60).
		routes.before(ctx -> applyHostPolicy(ctx, hostPolicy));
		WebSocketPolicy.before(routes, ctx -> applyHostPolicy(ctx, hostPolicy));

		routes.exception(HttpResponseException.class, (e, ctx) -> {
			// A status a route raised itself, such as BadRequestResponse
			if (!StreamedBody.replaceable(ctx, e)) return;
			if (VenueRouteFeature.isRestApi(ctx.routeRoles())) ApiErrors.write(ctx, e.getStatus(), e.getMessage());
			else renderHttpError(e, ctx);
		});

		routes.exception(Exception.class, (e, ctx) -> {
			// A route answers the outcomes it defines. An expected failure that
			// escapes it is a refusal in a situation it does not list, a 400 with
			// its reason. The venue's own failure is a 500: a fault with its report,
			// one reported where it happened, or anything else, which is the
			// venue's own fault in handling the request, logged here and named only
			// by its type, the report naming the request's id, which the log line
			// carries too; or its data failing an integrity check, with its message
			// (COG-21, ERRORS.md). The same holds on every route.
			String requestId = RequestLog.id(ctx);
			CoviaException reported = FaultException.within(
				REQUEST.formatted(ctx.method(), ctx.path(), requestId), FaultException.VENUE, e);
			boolean fault = CoviaException.isVenueFailure(reported);
			if (!StreamedBody.replaceable(ctx, reported)) return;
			if (VenueRouteFeature.isRestApi(ctx.routeRoles())) {
				ApiErrors.write(ctx, fault ? 500 : 400, reported.getMessage());
				return;
			}
			if (!fault) {
				renderHttpError(new BadRequestResponse(reported.getMessage()), ctx);
				return;
			}
			Map<String, String> details = new java.util.LinkedHashMap<>();
			details.put("error", reported.getMessage());
			if (requestId != null) details.put("requestId", requestId);
			renderHttpError(new InternalServerErrorResponse("Internal server error", details), ctx);
		});

		// One owner for CORS admission and response headers. The old combination
		// of Javalin's plugin plus an unconditional after-filter could reject an
		// origin with 400 and then add an allow header anyway. A parsed policy also
		// lets the loopback sentinel match literal hosts on any port without DNS.
		routes.before(ctx -> applyCorsPolicy(ctx, corsPolicy, allowPrivateNetwork));
		webSockets.register(routes);

		// Browser hardening headers are not applied here, or anywhere globally:
		// the venue's own sign-in page and content endpoints set them as
		// defaults (SecurityHeaders), and an embedder's routes are left alone.

		// Native protocol routes and explicitly opted-in embedder routes publish
		// the venue and the lattice root after handling. Matching by endpoint role
		// prevents an unrelated /api/* route from acquiring Covia persistence semantics.
		routes.afterMatched(ctx -> {
			// A handler unwinding across shutdown (an SSE stream ended by close) must
			// not sync a store the same close sequence is releasing; close takes
			// the final flush.
			if (!closed.get() && VenueRouteFeature.syncsLattice(ctx.routeRoles())) {
				engine.syncState();
			}
		});

		// Auth middleware: endpoint roles, not URL prefixes, select policy.
		AuthMiddleware.register(routes, engine, authenticator);

		// Rate limiting: per-caller token bucket, keyed on the identity the auth
		// middleware just resolved (all anonymous callers share the venue :public
		// DID → one bucket). Raw opted-in routes fall back to the connection IP.
		// Registered AFTER auth so the caller DID is set. A denied request
		// short-circuits with 429 + Retry-After before any handler runs.
		if (config.isRateLimitEnabled()) {
			rateLimiter = new RateLimiter(config.getRateLimitBurst(), config.getRateLimitRps());
			Handler limit = ctx -> {
				if (VenueRouteFeature.usesRateLimit(ctx.routeRoles())) {
					enforceRateLimit(ctx);
				}
			};
			routes.beforeMatched(limit);
			WebSocketPolicy.before(routes, limit);
			log.info("Rate limiting enabled: {} req/s, burst {} per caller",
				(long) config.getRateLimitRps(), (long) config.getRateLimitBurst());
			log.info("Authentication throttle: {} failures/min (burst {}) and {} in flight per client address; "
				+ "trusted proxies: {}", (long) config.getAuthFailuresPerMinute(),
				(long) config.getAuthFailureBurst(), config.getAuthConcurrency(), config.getTrustedProxies());
		}

		addLoginRoutes(routes);
		addAPIRoutes(routes);
		mountDLFSWebDAV(routes);
	}

	/**
	 * Delegate HTTP semantics to Javalin, replacing only its unsafe HTML body.
	 * Javalin's mapper is responsible for status, media selection, structured
	 * details, and protocol headers such as {@code Allow}. Its HTML branch emits
	 * the unescaped plain-text result as {@code text/html}, so render that one
	 * representation safely here.
	 */
	private static void renderHttpError(HttpResponseException error, Context ctx) {
		HttpResponseExceptionMapper.INSTANCE.handle(error, ctx);
		if (!acceptsHtml(ctx)) return;

		StringBuilder body = new StringBuilder()
			.append("<!doctype html><html><head><meta charset=\"utf-8\">")
			.append("<title>Error ").append(error.getStatus())
			.append("</title></head><body><h1>Error ")
			.append(error.getStatus()).append("</h1><p>")
			.append(escapeHtml(error.getMessage())).append("</p>");
		if (!error.getDetails().isEmpty()) {
			body.append("<dl>");
			error.getDetails().forEach((name, value) -> body
				.append("<dt>").append(escapeHtml(name)).append("</dt><dd>")
				.append(escapeHtml(value)).append("</dd>"));
			body.append("</dl>");
		}
		ctx.contentType("text/html; charset=utf-8")
			.result(body.append("</body></html>").toString());
	}

	private static boolean acceptsHtml(Context ctx) {
		String accept = ctx.header("Accept");
		return (accept != null && accept.contains("text/html"))
			|| "text/html".equals(ctx.res().getContentType());
	}

	private static String escapeHtml(String value) {
		if (value == null) return "";
		return value.replace("&", "&amp;")
			.replace("<", "&lt;")
			.replace(">", "&gt;")
			.replace("\"", "&quot;")
			.replace("'", "&#39;");
	}

	/** Reason given to an origin the CORS policy refuses. */
	public static final String CORS_ORIGIN_DENIED = "CORS origin denied";
	/** Reason given to a request naming a host the venue does not answer to (security#60). */
	public static final String HOST_DENIED = "Host not served by this venue";

	/**
	 * Refuses a request whose {@code Host}, or {@code X-Forwarded-Host} from a
	 * trusted proxy, is not a name this venue answers to, with 421 Misdirected
	 * Request, before any handler or CORS header.
	 */
	private void applyHostPolicy(Context ctx, Config.HostPolicy policy) {
		if (!policy.enforced()) return;
		String host = ctx.header("Host");
		String forwarded = null;
		TrustedProxies proxies = config.getTrustedProxies();
		if (proxies != null && proxies.trusts(ctx.ip())) {
			forwarded = ctx.header("X-Forwarded-Host");
		}
		if (policy.allows(host) && policy.allows(forwarded)) return;
		log.warn("Refused a request for host {} (forwarded {}) from {}: not a name this venue answers to; "
			+ "list it in allowedHosts if it should be", host, forwarded, ctx.ip());
		ApiErrors.write(ctx, 421, HOST_DENIED);
		ctx.skipRemainingHandlers();
	}

	/** What failed, when the venue fails handling a request: its method, path and id ({@link RequestLog}) follow. */
	public static final String REQUEST = "Request %s %s (id %s)";
	/** Opening of the reason given to a caller over its request rate; the wait follows. */
	public static final String RATE_LIMITED = "Rate limit exceeded; retry after ";

	/**
	 * Request headers a page from an allowed origin may send, beyond those the
	 * browser always lets through. The MCP and A2A ones are what their
	 * specifications have a client send: {@code Mcp-Method} and {@code Mcp-Name}
	 * come with an MCP client's first request from revision 2026-07-28 on, before
	 * it knows which revision the venue speaks. {@code Last-Event-ID} resumes an
	 * event stream read with {@code fetch}, as one that needs a token has to be.
	 */
	private static final String CORS_ALLOWED_HEADERS = String.join(", ",
		"content-type", "authorization", "last-event-id", "x-covia-ucans",
		"mcp-session-id", "mcp-protocol-version", "mcp-method", "mcp-name",
		"a2a-version", "a2a-extensions");

	/**
	 * Response headers such a page may read. {@code WWW-Authenticate} tells an
	 * MCP client where to sign in.
	 */
	private static final String CORS_EXPOSED_HEADERS = "ETag, Location, Retry-After, WWW-Authenticate, X-Request-Id, Mcp-Session-Id";

	/** Applies CORS before routing so a denied origin cannot reach a handler. */
	private void applyCorsPolicy(Context ctx, Config.CorsPolicy policy,
			boolean allowPrivateNetwork) {
		if (!policy.enabled()) return; // explicit opt-out: no CORS headers or rejection

		String origin = ctx.header("Origin");
		if (origin == null) {
			// Preserve the legacy wildcard behaviour: non-CORS responses also
			// advertise '*'. Specific policies cannot choose a value without Origin.
			if (policy.anyOrigin()) {
				ctx.header("Access-Control-Allow-Origin", "*");
				ctx.header("Access-Control-Expose-Headers", CORS_EXPOSED_HEADERS);
				if (allowPrivateNetwork) {
					ctx.header("Access-Control-Allow-Private-Network", "true");
				}
			}
			return;
		}

		String allowed = policy.allowedOriginHeader(origin);
		if (allowed == null) {
			ApiErrors.write(ctx, 403, CORS_ORIGIN_DENIED);
			ctx.skipRemainingHandlers();
			return;
		}

		ctx.header("Access-Control-Allow-Origin", allowed);
		ctx.header("Access-Control-Expose-Headers", CORS_EXPOSED_HEADERS);
		if (!"*".equals(allowed)) ctx.header("Vary", "Origin");
		// Private Network Access lets a public web origin reach a venue on a
		// private/loopback address from the browser. Off by default and emitted
		// only after the request origin passes the configured CORS policy.
		if (allowPrivateNetwork) {
			ctx.header("Access-Control-Allow-Private-Network", "true");
		}

		// Handle browser preflights here rather than on /api/* only. MCP and A2A
		// are also browser-facing HTTP surfaces and were covered by Javalin's
		// former global CORS plugin.
		if ("OPTIONS".equalsIgnoreCase(ctx.method().toString())
				&& ctx.header("Access-Control-Request-Method") != null) {
			ctx.status(204);
			ctx.removeHeader("Content-type");
			ctx.header("Access-Control-Allow-Headers", CORS_ALLOWED_HEADERS);
			ctx.header("Access-Control-Allow-Methods", "GET,HEAD,PUT,PATCH,POST,DELETE");
			ctx.header("Vary", "Origin, Access-Control-Request-Headers");
			ctx.skipRemainingHandlers();
		}
	}

	/**
	 * Rate-limit {@code before} filter. Keys the token bucket on the caller
	 * identity resolved by {@link AuthMiddleware} (authenticated DID, or the
	 * shared {@code :public} DID for native anonymous callers). An opted-in raw
	 * route without identity is keyed on the connection IP. A denied request is
	 * answered 429 + {@code Retry-After} and short-circuits before any handler.
	 * CORS preflight ({@code OPTIONS}) is never throttled.
	 */
	private void enforceRateLimit(Context ctx) {
		if ("OPTIONS".equalsIgnoreCase(ctx.method().toString())) return;
		AString did = AuthMiddleware.getVenueUserDID(ctx);
		String key = (did != null) ? did.toString()
			: "ip:" + RelayedRequests.clientAddress(ctx, config.getTrustedProxies());
		if (!rateLimiter.tryAcquire(key)) {
			long retry = rateLimiter.retryAfterSeconds(key);
			ctx.header("Retry-After", Long.toString(retry));
			ApiErrors.write(ctx, 429, RATE_LIMITED + retry + "s");
			ctx.skipRemainingHandlers();
		}
	}

	/**
	 * The OAuth <em>connection</em> callback (not login): the provider redirects
	 * the user's browser here after approval. Unauthenticated by nature, so it
	 * connects nothing: the {@code oauth} adapter holds the approval under a
	 * one-time completion code, which goes to the connect's {@code returnTo}
	 * app or onto the page, and {@code oauth:complete} from the account that
	 * started the connect finishes it. Every outcome is rendered, never thrown.
	 */
	private void handleOAuthConnectCallback(Context ctx) {
		covia.adapter.OAuthAdapter oauth = engine.findAdapter(covia.adapter.OAuthAdapter.class);
		if (oauth == null) {
			ctx.status(404).result("OAuth connections are not enabled on this venue");
			return;
		}
		// The response carries a one-time code: kept out of caches and Referer headers
		ctx.header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer");
		covia.adapter.OAuthAdapter.Callback done = oauth.callback(ctx.pathParam("provider"),
			ctx.queryParam("state"), ctx.queryParam("code"), ctx.queryParam("error"));
		if (done.redirect() != null) {
			ctx.redirect(done.redirect());
			return;
		}
		String title = done.ok() ? "Approved" : "Not connected";
		ctx.status(done.ok() ? 200 : 400).html("<!doctype html><html><head><meta charset=\"utf-8\"><title>" + title
			+ "</title></head><body style=\"font-family:system-ui,sans-serif;max-width:32rem;margin:4rem auto;padding:0 1rem\">"
			+ "<h1>" + title + "</h1><p>" + escapeHtml(done.message()) + "</p>"
			+ (done.ok() ? "<p style=\"font-size:1.25rem;user-select:all\"><code>" + escapeHtml(done.code()) + "</code></p>" : "")
			+ "</body></html>");
	}

	private void addLoginRoutes(RoutesConfig app) {
		// The OAuth *connection* callback is independent of login providers.
		app.get("/auth/connect/{provider}/callback", this::handleOAuthConnectCallback);
		if (oauthProvider != null) oauthProvider.addRoutes(app);

		if (!loginProviders.hasProviders()) return;

        app.post("/auth/exchange", loginProviders::handleExchange);

        // Login route for any provider
        app.get("/auth/{provider}", loginProviders::handleLogin);

        // Callback route for any provider
        app.get("/auth/{provider}/callback", loginProviders::handleCallback);

        // Simple login page listing configured providers: the one venue page
        // another site could usefully frame, so it carries the hardening defaults.
        app.get("/login", ctx -> {
            SecurityHeaders.page(ctx, config);
            ctx.html(loginProviders.renderLoginPage());
        });
	}

	/**
	 * OpenAPI document at {@code /openapi}, rendered at {@code /swagger} and
	 * {@code /redoc}. The document covers the REST surface ({@code /api/v1/*}
	 * plus the DID documents); the venue's other protocol endpoints — A2A
	 * ({@code /a2a*}, agent cards), MCP ({@code /mcp}), and the auth/login
	 * pages — are deliberately excluded: each has its own discovery mechanism
	 * (agent card, MCP initialize, login page).
	 */
	protected void addOpenApiPlugins(JavalinConfig config) {
		String docsPath = "/openapi";

		config.registerPlugin(new OpenApiPlugin(pluginConfig -> {
			pluginConfig
			.withDocumentationPath(docsPath)
			.withDefinitionConfiguration((version, definition) -> {
				definition.info(info -> {
					// The contract major is the /api/v1 path prefix; info.version
					// tracks the venue build, which is what fixes the set of
					// endpoints and parameters this document describes.
					info.title("Covia API v1");
					info.version(Utils.getVersion());
				});
			});
		}));

		config.registerPlugin(new SwaggerPlugin(swaggerConfiguration->{
			swaggerConfiguration.documentationPath = docsPath;
		}));

		config.registerPlugin(new ReDocPlugin(reDocConfiguration->{
			reDocConfiguration.documentationPath = docsPath;
		}));
	}

	/** The MCP endpoint, or null when the venue has no {@code mcp} config block. */
	public MCP getMcp() {
		return mcp;
	}

	/**
	 * What answers MCP requests that come through a relay, for a
	 * {@link covia.venue.relay.RelayClient} to be given: it passes each to this
	 * venue's own {@code /mcp}, whichever server that has. Such a request always
	 * signs in, is counted apart from requests of this machine's, and says in
	 * its route that a relay carried it. The listening GET is refused, and an
	 * answer is always whole.
	 *
	 * @param settings the relay client's settings
	 */
	public Function<RelayRequest, RelayAnswer> relayedMcp(RelaySettings settings) {
		return RelayedRequests.mcp(this::localMcp, settings);
	}

	/** The address of this venue's MCP endpoint from this machine. */
	private URI localMcp() {
		String host = config.getBindAddress();
		if (host == null || host.equals("0.0.0.0")) host = "127.0.0.1";
		if (host.equals("::")) host = "::1";
		return URI.create("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port() + "/mcp");
	}

	/**
	 * Full shutdown: stops the HTTP server, closes the application, which
	 * unmounts the venue and so closes its engine with a final flush, then
	 * closes NodeServer, the lattice host and the store.
	 *
	 * <p>The engine's close must run BEFORE nodeServer.close() so its final
	 * root publication and durability barrier complete while the host remains
	 * available. NodeServer saves nothing on close. This venue opened the host,
	 * so it closes it after the node: closing the host stops its sync and flush
	 * workers, and its final checkpoint is the last save before the store
	 * closes. EMBEDDING.md, "Starting and stopping", gives the same order.</p>
	 *
	 * <p>The close runs once. A caller that finds it under way waits for it, so a
	 * JVM shutdown cannot close the store files beneath a save in progress.</p>
	 */
	public void close() {
		closeOnce.run();
	}

	/**
	 * A failed launch's cleanup, through the same once-only close, so a JVM
	 * shutdown during it waits for it too. If a close is already under way, waits
	 * for that one, whose failures are then logged rather than suppressed.
	 */
	private void closeAfterFailedLaunch(Throwable failure) {
		launchFailure = failure;
		closeOnce.run();
	}

	/**
	 * Releases server resources in reverse ownership order, then withdraws the
	 * JVM shutdown hook: only once the store is closed, so a shutdown beginning
	 * mid-close still waits for it. Whatever one release throws, an Error
	 * included, the rest still happen. During failed launch, cleanup failures are
	 * suppressed onto the initiating failure; during normal close they are logged.
	 */
	private void closeResources(Throwable launchFailure) {
		if (!closed.compareAndSet(false, true)) return; // idempotent — already closed
		try {
			releaseResources(launchFailure);
		} finally {
			if (closesOnJvmShutdown) Shutdown.removeHook(Shutdown.SERVICE, closeOnce);
		}
	}

	private void releaseResources(Throwable launchFailure) {
		MCP ownedMcp = mcp;
		if (ownedMcp != null) {
			try {
				ownedMcp.close(); // end SSE streams: their handlers unwind against a live engine
			} catch (Throwable e) {
				recordCloseFailure(launchFailure, "MCP close failed", e);
			}
		}
		Javalin app = javalin;
		javalin = null;
		if (app != null) {
			try {
				webSockets.close(); // their handlers see the close against a live engine
			} catch (Throwable e) {
				recordCloseFailure(launchFailure, "WebSocket close failed", e);
			}
			try {
				app.stop();
			} catch (Throwable e) {
				recordCloseFailure(launchFailure, "HTTP server close failed", e);
			}
		}
		CoviaApplication ownedApplication = application;
		if (ownedApplication != null) {
			try {
				ownedApplication.close(); // unmounts the venue: its engine's final synchronous flush
			} catch (Throwable e) {
				recordCloseFailure(launchFailure, "Engine close failed", e);
			}
		}
		NodeServer<Index<Keyword, ACell>> ownedNode = nodeServer;
		if (ownedNode != null) {
			try {
				ownedNode.close(); // stops the node; it saves nothing
			} catch (Throwable e) {
				recordCloseFailure(launchFailure, "NodeServer close failed", e);
			}
		}
		LatticeHost<Index<Keyword, ACell>> ownedHost = host;
		host = null;
		if (ownedHost != null) {
			try {
				ownedHost.close(); // final checkpoint: retains the root, then flushes
			} catch (Throwable e) {
				recordCloseFailure(launchFailure, "Lattice host close failed", e);
			}
		}
		AStore ownedStore = store;
		store = null;
		if (ownedStore != null) {
			try {
				ownedStore.close(); // after an online GC: deletes the superseded file, or defers while pinned
			} catch (Throwable e) {
				recordCloseFailure(launchFailure, "Store close failed", e);
			}
		}
		EtchStore ownedCollected = collectedStore;
		collectedStore = null;
		if (ownedCollected != null) {
			try {
				ownedCollected.close(); // clean-close the successor: a dirty v3 file is refused on open
			} catch (Throwable e) {
				recordCloseFailure(launchFailure, "Collected store close failed", e);
			}
		}
	}

	/**
	 * Online GC of this venue's store (covia#452) — see {@link StoreControl}.
	 * One cycle per process: after cutover the venue keeps using the old handle
	 * as a view (NodeServer's store is final), so the successor cannot start a
	 * further cycle here; a restart adopts the collected file and starts afresh.
	 */
	private final class StoreMaintenance implements StoreControl {
		private final Object cycleLock = new Object();
		private boolean collecting;
		private volatile boolean cancelRequested;

		private EtchStore etchStore() {
			if (!(store instanceof EtchStore etch) || !config.isPersistentFileStore()) {
				throw new UnsupportedException("Store garbage collection needs a persistent file store;"
					+ " this venue's store is '" + config.getStore() + "'");
			}
			return etch;
		}

		@Override
		public Status status() {
			EtchStore etch = etchStore();
			EtchStore done = collectedStore;
			return new Status(etch.getFile().getPath(), etch.getEtch().getDataLength(),
				etch.isGCInProgress(), etch.isGCComplete(), done != null,
				(done != null) ? done.getFile().getPath() : null,
				(done != null) ? done.getEtch().getDataLength() : 0L);
		}

		@Override
		public Result collect() throws IOException {
			return collect(null);
		}

		@Override
		public Result collect(String backupFile) throws IOException {
			return collect(backupFile, null);
		}

		@Override
		public Result collect(String backupFile, Boolean retainSuperseded) throws IOException {
			EtchStore etch = etchStore();
			File file = etch.getFile();
			boolean retain = retainSuperseded == null ? config.isEtchGcRetainSuperseded() : retainSuperseded;
			if (backupFile != null && Boolean.FALSE.equals(retainSuperseded)) {
				throw new InvalidInputException(covia.adapter.VenueAdapter.BACKUP_RETENTION_DISABLED);
			}
			// Reject occupied/reserved paths before starting a cycle. Convex
			// validates again and creates the link without replacing anything.
			File requested = backupFile == null ? (retain ? StartupCollection.checkpointFile(file) : null) : new File(backupFile);
			requireNoBackup(requested);
			File backup = requested == null ? null : etch.validateGCBackup(requested);
			synchronized (cycleLock) {
				if (collectedStore != null) {
					throw new InvalidStateException("The store was already collected in this process;"
						+ " restart the venue to collect again (the collected file is adopted on the next start)");
				}
				if (collecting || etch.isGCInProgress()) {
					throw new UnavailableException("A store collection is already in progress");
				}
				long bytes = file.length();
				long free = Files.getFileStore(file.getAbsoluteFile().toPath()).getUsableSpace();
				if (free < bytes) {
					throw new UnavailableException("Not enough free disk to collect the store: the cycle needs about "
						+ bytes + " bytes, " + free + " available");
				}
				collecting = true;
				cancelRequested = false;
			}
			long started = System.currentTimeMillis();
			long before = etch.getEtch().getDataLength();
			try {
				// Include acknowledged in-memory venue state in the pre-cycle root.
				// Subsequent concurrent writes belong to the collected live store.
				engine.flush();
				before = etch.getEtch().getDataLength();
				etch.startGC();
				etch.transferGC();
				List<Hash> missing = etch.verifyGC();
				if (!missing.isEmpty()) {
					throw new IOException(missing.size()
						+ " value(s) reachable from the root are missing from the collected file");
				}
				// A file created at the backup path since preflight is refused
				// here too, before the cutover checks again
				requireNoBackup(backup);
				EtchStore successor = etch.completeGC(backup);
				collectedStore = successor; // closed after the old handle in close()
				long after = successor.getEtch().getDataLength();
				long elapsed = System.currentTimeMillis() - started;
				log.info("Etch GC online: {} -> {} bytes in {} ms; now writing to {}; retained checkpoint: {}",
					before, after, elapsed, successor.getFile(), backup);
				return new Result(before, after, elapsed, file.getPath(), successor.getFile().getPath(),
					backup == null ? null : backup.getPath());
			} catch (IOException | RuntimeException e) {
				// A cancel rolled the cycle back under this collection, which
				// therefore ends cancelled, not failed
				if (cancelRequested) throw (CancellationException) new CancellationException().initCause(e);
				// The original file is untouched: roll the cycle back so the
				// store is exactly as before
				if (etch.isGCInProgress()) {
					try {
						etch.cancelGC();
					} catch (IOException | RuntimeException cancelFailure) {
						log.warn("Etch GC cancel failed for {} (recovery rolls an abandoned cycle"
							+ " forward on a later start)", file, cancelFailure);
					}
				}
				throw e;
			} finally {
				synchronized (cycleLock) {
					collecting = false;
				}
			}
		}

		@Override
		public void cancel() throws IOException {
			EtchStore etch = etchStore();
			cancelRequested = true;
			if (etch.isGCInProgress()) etch.cancelGC();
		}

		/** Refuses a backup path where a file already is: a checkpoint never replaces one. */
		private static void requireNoBackup(File backup) {
			if (backup != null && Files.exists(backup.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
				throw new ConflictException(StoreControl.BACKUP_EXISTS.formatted(backup));
			}
		}
	}

	private static void recordCloseFailure(Throwable launchFailure, String message, Throwable failure) {
		if (launchFailure != null) {
			// One error can come from both, and none can suppress itself
			if (failure != launchFailure) launchFailure.addSuppressed(failure);
		} else if (failure instanceof Error) {
			log.error(message, failure);
		} else {
			log.warn(message, failure);
		}
	}
}
