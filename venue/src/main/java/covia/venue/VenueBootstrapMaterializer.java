package covia.venue;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Path;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import java.util.function.Consumer;
import covia.lattice.CoviaPath;
import covia.lattice.CoviaValue;
import covia.lattice.Entry;
import covia.adapter.AAdapter;
import covia.adapter.CoviaAdapter;
import covia.api.Fields;

/**
 * Materialises adapter registrations and venue-owned bootstrap state, each
 * write one native lattice transaction on the venue state.
 *
 * <p>A transaction over the venue state supplies a private draft, retries
 * conflicts and commits atomically. An adapter's installed assets go to the
 * draft's {@code :assets}; each {@code v/} path is reached as the venue user's
 * path it stands for ({@link CoviaAdapter#venueGlobals}) in the same draft.
 * Catalog and introspection writes are validated against that draft; an
 * exception discards the entire attempt. No operation dispatch or Job records
 * are involved.</p>
 *
 * <p>A venue's start writes every adapter registered with it, and the
 * complete bootstrap snapshot, in one transaction
 * ({@link #writeRegistrations}); each adapter's writes there may be a
 * subtransaction of their own, discarded alone if they fail. A registration
 * after that, and every other change to a single adapter or module for the
 * runtime adapter lifecycle ({@link Engine#enableAdapter},
 * {@link Engine#disableAdapter}, {@link Modules#load}, {@link Modules#unload}),
 * is one transaction of its own, so the catalog never shows a half-applied
 * adapter.</p>
 */
final class VenueBootstrapMaterializer {

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VenueBootstrapMaterializer.class);

	/** A prepared engine always has its venue user, so this is a venue bug. */
	private static final String NO_VENUE_USER = "Venue user does not exist: the engine is not prepared";

	private static final AString K_OPERATIONS = Strings.intern("operations");
	private static final AString K_KERNEL = Strings.intern("kernel");
	private static final AString K_MODULE = Strings.intern("module");
	private static final AString K_ADAPTERS = Strings.intern("adapters");
	private static final AString K_PATH = Strings.intern("path");
	private static final AString K_SHA256 = Strings.intern("sha256");

	private final Engine engine;
	/** The venue state's callback-confined transaction draft. */
	private final VenueState draft;
	/** The venue user within {@link #draft}. */
	private final User venue;
	private final List<String> adapterNames;
	private final long startedAt;

	private VenueBootstrapMaterializer(Engine engine, VenueState draft, List<String> adapterNames, long startedAt) {
		this.engine = engine;
		this.draft = draft;
		AString did = engine.getDIDString();
		this.venue = (did == null) ? null : draft.users().user(did);
		if (venue == null) throw new IllegalStateException(NO_VENUE_USER);
		this.adapterNames = adapterNames;
		this.startedAt = startedAt;
	}

	private static void materialise(Engine engine, Consumer<VenueBootstrapMaterializer> action) {
		var names = engine.getAdapterNamesInRegistrationOrder();
		long started = engine.currentTimestamp().longValue();
		engine.getVenueState().execute(draft -> action.accept(new VenueBootstrapMaterializer(engine, draft, names, started)));
	}

	/**
	 * Writes adapter registrations in one transaction. For each adapter, in
	 * the order of {@code publishing} and then the rest of {@code storing}: its
	 * installed assets if it is among {@code storing}, and its catalog
	 * declarations and information if it is among {@code publishing}. With
	 * {@code bootstrap}, this is the complete snapshot: the adapter-owned
	 * subtrees and {@code v/info/adapters} are replaced, so {@code publishing}
	 * names every live adapter, and the venue's own information and modules
	 * are written too.
	 *
	 * <p>With {@code isolate}, each adapter's writes are a subtransaction: one
	 * that fails leaves none of that adapter's writes, the rest commit, and its
	 * failure is returned. Without, any failure discards the whole transaction
	 * and is thrown. A failure outside an adapter's writes always discards the
	 * whole transaction.</p>
	 *
	 * @return the failure of each adapter whose writes were discarded, by
	 *         identity; empty when every write committed
	 */
	static Map<AAdapter, Throwable> writeRegistrations(Engine engine, List<AAdapter> storing,
			List<AAdapter> publishing, boolean bootstrap, boolean isolate) {
		List<AAdapter> order = new ArrayList<>(publishing);
		for (AAdapter adapter : storing) if (!containsInstance(order, adapter)) order.add(adapter);
		var names = engine.getAdapterNamesInRegistrationOrder();
		long started = engine.currentTimestamp().longValue();
		Map<AAdapter, Throwable> failed = new IdentityHashMap<>();
		engine.getVenueState().execute(draft -> {
			// The callback may run again: only the committed run's failures count
			failed.clear();
			VenueBootstrapMaterializer materializer = new VenueBootstrapMaterializer(engine, draft, names, started);
			if (bootstrap) materializer.resetAdapterSnapshots();
			for (AAdapter adapter : order) {
				boolean store = containsInstance(storing, adapter);
				boolean publish = containsInstance(publishing, adapter);
				if (!isolate) {
					materializer.writeRegistration(adapter, store, publish);
					continue;
				}
				try {
					// Discarded writes would leave the adapter failed until it is restarted
					StoreAttempts.run(() -> draft.execute(sub -> new VenueBootstrapMaterializer(engine, sub, names, started)
						.writeRegistration(adapter, store, publish)));
				} catch (RuntimeException | Error failure) {
					failed.put(adapter, failure);
				}
			}
			if (bootstrap) {
				materializer.writeVenueFacts();
				materializer.writeModules();
			}
		});
		if (bootstrap) covia.adapter.agent.Skills.validateVenueLibrary(engine);
		return failed;
	}

	private static boolean containsInstance(List<AAdapter> adapters, AAdapter adapter) {
		for (AAdapter a : adapters) if (a == adapter) return true;
		return false;
	}

	/**
	 * Writes ONE adapter's registration as one transaction, after the venue
	 * has started or outside its start: its installed assets and, with
	 * {@code publish}, its catalog declarations and
	 * {@code v/info/adapters/<name>} summary, in place of {@code previous}'s
	 * subtree when it replaces one. Existing catalog paths are deliberately
	 * replaced: reaching this method is already an operator-authorised
	 * registration decision, and the most recently registered adapter wins.
	 *
	 * @param previous the live adapter this one replaces, or null
	 */
	static void writeAdapter(Engine engine, AAdapter adapter, AAdapter previous, boolean publish) {
		materialise(engine, materializer -> {
			if (publish && previous != null) materializer.deleteVenuePath(ADAPTERS_ROOT + previous.getName());
			materializer.writeRegistration(adapter, true, publish);
		});
	}

	/** Backward-compatible catalog-only entry point, committed as one transaction. */
	static void materialiseAdapterCatalog(Engine engine) {
		materialise(engine, VenueBootstrapMaterializer::writeAdapterCatalog);
		covia.adapter.agent.Skills.validateVenueLibrary(engine);
	}

	/** Backward-compatible venue-info-only entry point, committed as one transaction. */
	static void materialiseVenueInformation(Engine engine) {
		materialise(engine, VenueBootstrapMaterializer::writeVenueInformation);
	}

	/** Atomically replaces one adapter's declarations and introspection, its assets already stored. */
	static void replaceAdapter(Engine engine, AAdapter previous, AAdapter replacement) {
		materialise(engine, materializer -> {
			materializer.deleteVenuePath(ADAPTERS_ROOT + previous.getName());
			materializer.writeAdapterDeclarations(replacement);
			materializer.writeAdapterOwnedRecords(replacement);
		});
	}

	/**
	 * Removes one adapter's live introspection — the runtime {@code disable} /
	 * module-unload path. Canonical catalog declarations deliberately remain:
	 * they are durable venue metadata and may be overwritten by a later load or
	 * deleted explicitly by the operator.
	 */
	static void dematerialiseAdapter(Engine engine, AAdapter adapter) {
		materialise(engine, materializer -> {
			materializer.deleteVenuePath("v/info/adapters/" + adapter.getName());
			materializer.deleteVenuePath(ADAPTERS_ROOT + adapter.getName());
		});
	}

	/** Publishes (or refreshes) one module's {@code v/info/modules/<name>} entry. */
	static void materialiseModule(Engine engine, Modules.LoadedModule module) {
		materialise(engine, materializer -> {
			materializer.writeAndValidateVenuePath(
				"v/info/modules/" + module.name(), moduleSummary(module));
		});
	}

	/** Retracts one module's {@code v/info/modules/<name>} entry. */
	static void dematerialiseModule(Engine engine, String moduleName) {
		materialise(engine, materializer -> {
			materializer.deleteVenuePath("v/info/modules/" + moduleName);
		});
	}

	/** One adapter's writes on the draft: its installed assets with {@code store}, its catalog and information with {@code publish}. */
	private void writeRegistration(AAdapter adapter, boolean store, boolean publish) {
		if (store) draft.assets().storeAll(adapter.getInstalledAssets(), adapter::installedMetadata);
		if (publish) {
			writeAdapterDeclarations(adapter);
			writeAdapterOwnedRecords(adapter);
		}
	}

	/**
	 * Empties the adapter-owned subtrees and {@code v/info/adapters}, which a
	 * complete snapshot replaces, before the adapters' records land in them,
	 * so adapters removed since the previous boot leave nothing behind.
	 */
	private void resetAdapterSnapshots() {
		writeAndValidateVenuePath("v/adapters", Maps.empty());
		writeAndValidateVenuePath("v/info/adapters", Maps.empty());
	}

	/** Writes every adapter declaration through ordinary cursors on the transaction draft. */
	private void writeAdapterCatalog() {
		// v/adapters/<name>/ is the adapter-owned subtree (ops/skills/templates
		// mirrored here, info and config added by writeVenueInformation). Reset it
		// with the same complete-snapshot rule as v/info/adapters, before the
		// declarations land in it.
		writeAndValidateVenuePath("v/adapters", Maps.empty());
		for (String adapterName : adapterNames) {
			AAdapter adapter = engine.getAdapter(adapterName);
			if (adapter == null) continue;
			writeAdapterDeclarations(adapter);
		}
	}

	/** An adapter's catalog declarations at their canonical paths and in its own {@code v/adapters/<name>/} subtree. */
	private void writeAdapterDeclarations(AAdapter adapter) {
		for (var declaration : adapter.pendingCatalogEntries.entrySet()) {
			writeCatalogDeclaration(adapter, declaration.getKey(), declaration.getValue());
		}
		for (var declaration : adapter.ownedCatalogEntries.entrySet()) {
			writeCatalogDeclaration(adapter, declaration.getKey(), declaration.getValue());
		}
	}

	/**
	 * The adapter-owned records at {@code v/adapters/<name>/info} (the same
	 * record as {@code v/info/adapters/<name>}) and {@code …/config}
	 * ({@link AAdapter#publicConfig()}).
	 */
	private void writeAdapterOwnedRecords(AAdapter adapter) {
		AMap<AString, ACell> summary = adapterSummary(adapter);
		writeAndValidateVenuePath("v/info/adapters/" + adapter.getName(), summary);
		writeAndValidateVenuePath(ADAPTERS_ROOT + adapter.getName() + "/info", summary);
		// config only when the adapter explicitly publishes one (AAdapter.publicConfig
		// is an allow-list, null by default); a reconfigure that stops publishing
		// removes the record.
		AMap<AString, ACell> config = null;
		try {
			config = adapter.publicConfig();
		} catch (RuntimeException e) {
			log.warn("Adapter '{}' publicConfig() failed; publishing nothing: {}", adapter.getName(), e.toString());
		}
		String configPath = ADAPTERS_ROOT + adapter.getName() + "/config";
		if (config != null) {
			writeAndValidateVenuePath(configPath, config);
		} else if (readVenuePath(configPath) != null) {
			deleteVenuePath(configPath);
		}
	}

	/** Root of the adapter-owned subtrees. */
	static final String ADAPTERS_ROOT = "v/adapters/";

	private void writeCatalogDeclaration(AAdapter adapter, String path, Hash assetHash) {
		validateCatalogPath(path);
		if (path.startsWith("v/models/")) validateModelTreePosition(path);
		writeAndValidateVenuePath(path, catalogMetadata(adapter, path, assetHash));
	}

	/** A lattice location cannot be both a model asset and a model namespace. */
	private void validateModelTreePosition(String path) {
		String[] segments = path.split("/", -1);
		String parent = "v/models";
		for (int i = 2; i < segments.length - 1; i++) {
			parent += "/" + segments[i];
			ACell value = readVenuePath(parent);
			if (value != null && !(value instanceof AMap<?, ?> map && map.get(Fields.OPERATION) == null)) {
				throw new IllegalStateException("Model catalog path crosses an existing leaf: " + path);
			}
		}
		ACell existing = readVenuePath(path);
		if (existing != null && (!(existing instanceof AMap<?, ?> map)
				|| (map.get(Fields.OPERATION) == null && !map.isEmpty()))) {
			throw new IllegalStateException("Model catalog path replaces an existing namespace: " + path);
		}
	}

	private static ACell catalogMetadata(AAdapter adapter, String path, Hash assetHash) {
		AMap<AString, ACell> metadata = adapter.installedMetadata(assetHash);
		if (metadata == null) {
			throw new IllegalStateException("Adapter '" + adapter.getName()
				+ "' catalog path /" + path + " references an uninstalled asset " + assetHash);
		}
		return metadata;
	}

	private static void validateCatalogPath(String path) {
		if (path == null || !(path.startsWith("v/ops/")
				|| path.startsWith("v/models/")
				|| path.startsWith("v/test/ops/")
				|| path.startsWith("v/test/models/")
				|| path.startsWith("v/agents/templates/")
				|| path.startsWith("v/skills/")
				|| path.startsWith(ADAPTERS_ROOT))) {
			throw new IllegalStateException("Unsupported bootstrap catalog path: " + path);
		}
	}

	/** Writes the complete introspection snapshot into the same transaction draft. */
	private void writeVenueInformation() {
		writeVenueFacts();
		// Adapter summaries are a complete bootstrap-owned snapshot. Reset this
		// subtree on the transaction draft so adapters removed since the previous
		// boot cannot leave stale introspection entries.
		writeAndValidateVenuePath("v/info/adapters", Maps.empty());
		// Each adapter's info (mirrored at v/adapters/<name>/info) and config.
		for (String adapterName : adapterNames) {
			AAdapter adapter = engine.getAdapter(adapterName);
			if (adapter == null) continue;
			writeAdapterOwnedRecords(adapter);
		}
		writeModules();
	}

	/** The venue's own facts under {@code v/info}: name, DID, version, start time, URL and protocols. */
	private void writeVenueFacts() {
		AString name = engine.config().getName();
		if (name != null) writeAndValidateVenuePath("v/info/name", name);
		writeAndValidateVenuePath("v/info/did", engine.getDIDString());
		writeAndValidateVenuePath("v/info/version", Strings.create(Engine.jarVersion()));
		writeAndValidateVenuePath("v/info/started", CVMLong.create(startedAt));

		// Where this venue is reachable, so an agent can tell a human "open
		// <url>/…" instead of guessing. Protocol- and feature-specific facts
		// (WebDAV mount, …) are published by their adapters via AAdapter.info().
		writeAndValidateVenuePath("v/info/url", Strings.create(engine.config().getBaseUrl()));
		boolean webdav = engine.config().isWebDAVEnabled();

		AVector<ACell> protocols = Vectors.of(
			(ACell) Strings.create("rest"),
			(ACell) Strings.create("mcp"),
			(ACell) Strings.create("a2a"));
		if (webdav) protocols = protocols.conj(Strings.create("dlfs-webdav"));
		writeAndValidateVenuePath("v/info/protocols", protocols);
	}

	/** Loaded venue modules under {@code v/info/modules}, a complete snapshot. */
	private void writeModules() {
		writeAndValidateVenuePath("v/info/modules", Maps.empty());
		for (Modules.LoadedModule module : engine.getModules()) {
			writeAndValidateVenuePath("v/info/modules/" + module.name(), moduleSummary(module));
		}
	}

	/**
	 * The adapter's {@code v/info/adapters/<name>} record: the framework's
	 * fields plus whatever the adapter publishes through {@link AAdapter#info()}
	 * (framework fields win on collision).
	 */
	private AMap<AString, ACell> adapterSummary(AAdapter adapter) {
		List<String> paths = new ArrayList<>(adapter.getOperationPaths());
		paths.sort(String::compareTo);
		AVector<ACell> operations = Vectors.empty();
		for (String path : paths) operations = operations.conj(Strings.create(path));
		AMap<AString, ACell> summary = null;
		try {
			summary = adapter.info();
		} catch (RuntimeException e) {
			log.warn("Adapter '{}' info() failed; publishing framework fields only: {}",
				adapter.getName(), e.toString());
		}
		if (summary == null) summary = Maps.empty();
		summary = summary
			.assoc(Fields.NAME, Strings.create(adapter.getName()))
			.assoc(Fields.DESCRIPTION, Strings.create(adapter.getDescription()))
			.assoc(K_OPERATIONS, operations)
			.assoc(K_KERNEL, CVMBool.of(engine.isKernelAdapter(adapter.getName())));
		// By the instance: one being registered is published before it replaces the one under its name
		Modules.LoadedModule module = engine.moduleOf(adapter);
		if (module != null) summary = summary.assoc(K_MODULE, Strings.create(module.name()));
		return summary;
	}

	/**
	 * Refreshes ONE adapter's {@code v/info/adapters/<name>} record — the
	 * reconfigure path — so {@link AAdapter#info()} reflects the effective
	 * configuration. Catalog declarations are untouched.
	 */
	static void materialiseAdapterInfo(Engine engine, AAdapter adapter) {
		materialise(engine, materializer -> {
			materializer.writeAdapterOwnedRecords(adapter);
		});
	}

	static AMap<AString, ACell> moduleSummary(Modules.LoadedModule module) {
		AVector<ACell> adapters = Vectors.empty();
		for (String name : module.adapterNames()) adapters = adapters.conj(Strings.create(name));
		AMap<AString, ACell> summary = Maps.of(
			Fields.NAME, Strings.create(module.name()),
			K_PATH, Strings.create(module.jar().toString()),
			K_ADAPTERS, adapters);
		if (module.sha256() != null) summary = summary.assoc(K_SHA256, Strings.create(module.sha256()));
		return summary;
	}

	/** Writes to the draft, creating the levels above, then verifies the staged view immediately. */
	private void writeAndValidateVenuePath(String virtualPath, ACell value) {
		Entry entry = Entry.of(venue.resolve(venuePath(virtualPath)));
		entry.createLevels();
		entry.write(value);
		ACell actual = readVenuePath(virtualPath);
		if (!Objects.equals(value, actual)) {
			throw new IllegalStateException(
				"Bootstrap lattice write validation failed at /" + virtualPath);
		}
	}

	private ACell readVenuePath(String virtualPath) {
		return CoviaValue.read(venue.resolve(venuePath(virtualPath)));
	}

	/** Deletes from the draft, then verifies the path is gone. */
	private void deleteVenuePath(String virtualPath) {
		Entry.of(venue.resolve(venuePath(virtualPath))).delete();
		if (readVenuePath(virtualPath) != null) {
			throw new IllegalStateException(
				"Bootstrap lattice delete validation failed at /" + virtualPath);
		}
	}

	/** The venue user's path that the caller-visible path {@code v/x} stands for. */
	private static Path venuePath(String virtualPath) {
		Path path = CoviaPath.parse(virtualPath);
		if (path.count() < 2 || !"v".equals(path.get(0).toString())) {
			throw new IllegalArgumentException("Venue bootstrap path must start with v/: " + virtualPath);
		}
		return CoviaAdapter.venueGlobals(path);
	}

}
