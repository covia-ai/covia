package covia.adapter;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.auth.ucan.Capability;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.lattice.fs.DLPath;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.InvalidDefinitionException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.utils.MimeUtils;
import covia.utils.SettingPaths;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Filesystem operations on configured roots and canonical DLFS references.
 *
 * <p>The adapter is trusted venue code. Authorise each endpoint with the
 * original request before giving its path to NIO or {@link FileOperations}.
 * A resolved path carries no Covia grants. A copy reads its source and
 * creates its destination. A move also deletes its source. Apply each root's
 * write restrictions wherever that operation mutates it.</p>
 *
 * <p>Each configured root maps a name to a host path, temp directory, or DLFS view;
 * agents reference files by {@code root} + relative {@code path}. A temp
 * root's directory exists from its configuration until the root is removed or
 * the adapter closes; without configured roots there are none. A DLFS root may
 * select a relative {@code subpath}; this becomes the root's logical boundary,
 * so callers never include the physical subtree in operation paths. Access is
 * still authorised against the canonical DID-scoped DLFS resource.
 *
 * <h3>Configuration</h3>
 * <pre>
 * {
 *   "file": {
 *     "roots": {
 *       "workspace": "/srv/agent-workspace",
 *       "data":      { "path": "/srv/data", "readOnly": true },
 *       "documents": { "dlfs": "vault", "subpath": "agent-output" }
 *     }
 *   }
 * }
 * </pre>
 *
 * <p>{@code adapters.file.roots}, in the same shape, replaces {@code file.roots}.
 * Reconfiguring the adapter rebuilds its roots without a restart; a root whose
 * configuration is unchanged keeps its instance, and a temp root its directory.</p>
 *
 * <h3>Operations</h3>
 * <ul>
 *   <li>{@code file:roots}  — list configured roots</li>
 *   <li>{@code file:list}   — list directory entries</li>
 *   <li>{@code file:read}   — read a file (text/bytes/json)</li>
 *   <li>{@code file:create} — create a new file from a content descriptor</li>
 *   <li>{@code file:write}  — write a file (text/value/bytes)</li>
 *   <li>{@code file:append} — append text to a file</li>
 *   <li>{@code file:move}   — rename or relocate between authorised paths</li>
 *   <li>{@code file:copy}   — copy between authorised paths</li>
 *   <li>{@code file:delete} — delete a file or empty directory</li>
 *   <li>{@code file:mkdir}  — create a directory</li>
 *   <li>{@code file:stat}   — an entry's type, size, times and, in DLFS, metadata</li>
 *   <li>{@code file:setMetadata} — set or clear a DLFS entry's application metadata</li>
 * </ul>
 *
 * <h3>Path safety</h3>
 * <p>User-provided paths are resolved against the root, normalised, and
 * verified to be inside the root's canonical path. Symlinks that escape the
 * root are rejected when the target exists; for missing targets (e.g. write,
 * mkdir) the parent's real path is checked.
 */
public class FileAdapter extends AAdapter implements covia.venue.storage.ContentProvider, AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(FileAdapter.class);

	private static final String ASSETS_PATH = "/adapters/file/";

	private static final AString FIELD_ROOT = Strings.intern("root");
	private static final AString FIELD_TO_ROOT = Strings.intern("toRoot");
	private static final AString FIELD_PATH = Strings.intern("path");
	private static final AString FIELD_FROM = Strings.intern("from");
	private static final AString FIELD_TO = Strings.intern("to");
	private static final AString FIELD_MODE = Strings.intern("mode");
	private static final AString FIELD_TEMP = Strings.intern("temp");
	private static final AString FIELD_PREFIX = Strings.intern("prefix");
	private static final AString FIELD_DLFS = Strings.intern("dlfs");
	private static final AString FIELD_SUBPATH = Strings.intern("subpath");
	private static final AString FIELD_DESCRIPTION = Strings.intern("description");

	/**
	 * A configured root: a host-filesystem directory, an ephemeral temp dir, or a
	 * DLFS drive. A DLFS root resolves against the caller's own drive, so its
	 * paths go through {@link DLFSAdapter} on every request.
	 */
	private static abstract class Root {
		/** The configuration this root was built from: a reconfiguration that
		 *  leaves it unchanged keeps this instance, and a temp root its directory. */
		final ACell spec;
		final boolean readOnly;
		/** Operator-supplied human-readable description as an AString, or null if absent.
		 *  Kept as AString since it originates from the config map and flows
		 *  back out via {@code Maps.of} unchanged. */
		final AString description;
		Root(ACell spec, boolean readOnly, AString description) {
			this.spec = spec;
			this.readOnly = readOnly;
			this.description = description;
		}
		abstract String displayPath();
		abstract String kind();
	}

	private static final class HostRoot extends Root {
		final Path canonical;
		/** For a temp root, the hook that deletes its directory if the JVM exits first; null for a host root. */
		final Thread exitCleanup;
		HostRoot(ACell spec, Path canonical, boolean readOnly, Thread exitCleanup, AString description) {
			super(spec, readOnly, description);
			this.canonical = canonical;
			this.exitCleanup = exitCleanup;
		}
		@Override String displayPath() { return canonical.toString(); }
		@Override String kind() { return exitCleanup != null ? "temp" : "host"; }
	}

	private static final class DLFSRoot extends Root {
		final String driveName;
		final String subpath;
		DLFSRoot(ACell spec, String driveName, String subpath, boolean readOnly, AString description) {
			super(spec, readOnly, description);
			this.driveName = driveName;
			this.subpath = subpath;
		}
		@Override String displayPath() {
			return "dlfs:" + driveName + (subpath == null ? "" : "/" + subpath);
		}
		@Override String kind() { return "dlfs"; }
	}

	public static final String ROOTS_NOT_A_MAP = "adapters.file.roots must be an object of root names to roots";
	/** Logged for a root that cannot be used: where it is, then why. */
	private static final String ROOT_SKIPPED = "FileAdapter: {} skipped: {}";

	/**
	 * Resolved roots, replaced whole on install and on each reconfiguration, so
	 * a request sees one set of roots from start to finish.
	 */
	private volatile Map<String, Root> roots = Map.of();

	/** {@code adapters.file.roots}, which replaces {@code file.roots}; null when unset. */
	private AMap<AString, ACell> adapterRoots;

	@Override
	public String getName() {
		return "file";
	}

	@Override
	public String getDescription() {
		return "Filesystem access for agents over a uniform tool surface. Reads, writes, lists, and manages "
			+ "files within operator-configured named roots. Each root can be backed by a host directory, "
			+ "an ephemeral temp dir (deleted when the adapter closes), or a DLFS drive (lattice-backed, per-user). "
			+ "Agents address files by root name + relative path regardless of backend. With no roots "
			+ "configured there are none.";
	}

	/**
	 * Takes {@code roots} from the adapter's own settings. Once installed, the
	 * roots are rebuilt at once, so {@code venue:adapter/configure} adds,
	 * changes or removes a root without a restart.
	 */
	@Override
	public void configure(AMap<AString, ACell> config, boolean strict) {
		ACell raw = (config == null) ? null : config.get(Config.ROOTS);
		AMap<AString, ACell> configured = RT.ensureMap(raw);
		if (raw != null && configured == null) throw new ConfigurationException(ROOTS_NOT_A_MAP);
		adapterRoots = configured;
		if (engine != null) loadRoots();
	}

	@Override
	public void install(Engine engine) {
		super.install(engine);
		loadRoots();
	}

	@Override
	protected void installAssets() {
		// The adapter's own skill: v/skills/files lives and dies with this adapter.
		installSkill("data/files", "/skills/files.json");
		installAsset("file/roots",  ASSETS_PATH + "roots.json");
		installAsset("file/list",   ASSETS_PATH + "list.json");
		installAsset("file/tree",   ASSETS_PATH + "tree.json");
		installAsset("file/read",   ASSETS_PATH + "read.json");
		installAsset("file/create", ASSETS_PATH + "create.json");
		installAsset("file/write",  ASSETS_PATH + "write.json");
		installAsset("file/append", ASSETS_PATH + "append.json");
		installAsset("file/move",   ASSETS_PATH + "move.json");
		installAsset("file/copy",   ASSETS_PATH + "copy.json");
		installAsset("file/delete", ASSETS_PATH + "delete.json");
		installAsset("file/mkdir",  ASSETS_PATH + "mkdir.json");
		installAsset("file/stat",   ASSETS_PATH + "stat.json");
		installAsset("file/set-metadata", ASSETS_PATH + "setMetadata.json");
	}

	// ==================== Configuration ====================

	private void loadRoots() {
		AMap<AString, ACell> rootsCfg = adapterRoots;
		String path = "adapters.file.roots";
		if (rootsCfg == null) {
			path = "file.roots";
			AMap<AString, ACell> fileCfg = engine.config().getFileConfig();
			rootsCfg = (fileCfg != null) ? RT.ensureMap(fileCfg.get(Config.ROOTS)) : null;
		}

		Map<String, Root> previous = roots;
		Map<String, Root> next = new LinkedHashMap<>();
		if (rootsCfg != null) {
			for (var entry : rootsCfg.entrySet()) {
				String name = entry.getKey().toString();
				String at = SettingPaths.entry(path, rootsCfg.keySet(), name);
				Root root = keepOrLoad(previous, at, name, entry.getValue());
				if (root != null) next.put(name, root);
			}
		}

		roots = java.util.Collections.unmodifiableMap(next);
		// A temp root the new roots no longer hold is gone with its files
		for (Root old : previous.values()) {
			if (!next.containsValue(old)) discard(old);
		}
	}

	/**
	 * Deletes the directories of this adapter's temp roots: it is being
	 * replaced, unloaded or shut down, and its roots go with it.
	 */
	@Override
	public void close() {
		Map<String, Root> closing = roots;
		roots = Map.of();
		for (Root root : closing.values()) discard(root);
	}

	/** Deletes a temp root's directory and its JVM-exit hook; any other root holds nothing to delete. */
	private static void discard(Root root) {
		if (!(root instanceof HostRoot host) || host.exitCleanup == null) return;
		try {
			Runtime.getRuntime().removeShutdownHook(host.exitCleanup);
		} catch (IllegalStateException exiting) {
			return; // the JVM is exiting, and the hook deletes the directory
		}
		host.exitCleanup.run();
	}

	/** The previous root of this name if its configuration is unchanged, else a new one; null if it is skipped. */
	private Root keepOrLoad(Map<String, Root> previous, String at, String name, ACell spec) {
		Root old = previous.get(name);
		return (old != null && old.spec.equals(spec)) ? old : loadRoot(at, name, spec);
	}

	/**
	 * A root built from its configuration, or null when the configuration is
	 * unusable and the root skipped. The log says where the root is and what is
	 * wrong, never what was given.
	 */
	@SuppressWarnings("unchecked")
	private Root loadRoot(String at, String name, ACell raw) {
		try {
			if (raw instanceof AString s) {
				return addPathRoot(raw, name, s.toString(), false, null);
			} else if (raw instanceof AMap<?,?> m) {
				AMap<AString, ACell> rm = (AMap<AString, ACell>) m;
				boolean isTemp = RT.bool(rm.get(FIELD_TEMP));
				AString dlfsCell = RT.ensureString(rm.get(FIELD_DLFS));
				ACell subpathRaw = rm.get(FIELD_SUBPATH);
				AString subpathCell = RT.ensureString(subpathRaw);
				boolean readOnly = RT.bool(rm.get(Config.READ_ONLY));
				AString description = RT.ensureString(rm.get(FIELD_DESCRIPTION));
				if (subpathRaw != null && subpathCell == null) {
					throw new ConfigurationException("'subpath' must be a string");
				}
				if (subpathCell != null && dlfsCell == null) {
					throw new ConfigurationException(
						"'subpath' is only valid for a DLFS-backed root");
				}
				int variants = (isTemp ? 1 : 0) + (dlfsCell != null ? 1 : 0)
					+ (rm.containsKey(FIELD_PATH) && !isTemp ? 1 : 0);
				if (variants > 1) {
					throw new ConfigurationException("only one of 'path', 'temp' and 'dlfs' may be set");
				}
				if (isTemp) {
					AString prefixCell = RT.ensureString(rm.get(FIELD_PREFIX));
					AString parentCell = RT.ensureString(rm.get(FIELD_PATH));
					Path parent = (parentCell != null) ? Path.of(parentCell.toString()) : null;
					String prefix = (prefixCell != null) ? prefixCell.toString() : null;
					return addTempRoot(raw, name, prefix, parent, readOnly, description);
				} else if (dlfsCell != null) {
					String subpath = (subpathCell == null) ? null
						: normaliseDLFSSubpath(subpathCell.toString());
					return addDLFSRoot(raw, name, dlfsCell.toString(), subpath, readOnly, description);
				} else {
					AString p = RT.ensureString(rm.get(FIELD_PATH));
					if (p == null) {
						throw new ConfigurationException("one of 'path', 'temp' and 'dlfs' must be set");
					}
					return addPathRoot(raw, name, p.toString(), readOnly, description);
				}
			}
			throw new ConfigurationException("a root must be a string or an object");
		} catch (ConfigurationException e) {
			log.warn(ROOT_SKIPPED, at, e.getMessage());
		} catch (InvalidPathException e) {
			log.warn(ROOT_SKIPPED, at, "its path is not valid on this system");
		} catch (IOException | IllegalArgumentException e) {
			// Their messages repeat the path
			log.warn(ROOT_SKIPPED, at, "its directory cannot be opened (" + e.getClass().getSimpleName() + ")");
		}
		return null;
	}

	/** Normalises a portable provider-relative DLFS subtree path. */
	private static String normaliseDLFSSubpath(String configured) {
		if (configured == null || configured.isBlank()) {
			throw new ConfigurationException("'subpath' must not be empty");
		}
		String portable = configured.replace('\\', '/');
		if (portable.startsWith("/") || portable.matches("^[A-Za-z]:.*")) {
			throw new ConfigurationException("'subpath' must be relative");
		}
		java.util.ArrayList<String> segments = new java.util.ArrayList<>();
		for (String segment : portable.split("/")) {
			if (segment.isEmpty() || ".".equals(segment)) continue;
			if ("..".equals(segment)) {
				throw new ConfigurationException("'subpath' must not contain '..'");
			}
			segments.add(segment);
		}
		if (segments.isEmpty()) {
			throw new ConfigurationException("'subpath' must name a directory");
		}
		return String.join("/", segments);
	}

	private Root addPathRoot(ACell spec, String name, String pathStr, boolean readOnly, AString description) throws IOException {
		Path canonical = Path.of(pathStr).toAbsolutePath().normalize();
		if (!Files.isDirectory(canonical)) {
			throw new ConfigurationException("'path' is not an existing directory");
		}
		// Real path so symlink-rooted configs are normalised once.
		Path real = canonical.toRealPath();
		log.info("FileAdapter: root '{}' -> {}{}", name, real, readOnly ? " (read-only)" : "");
		return new HostRoot(spec, real, readOnly, null, description);
	}

	private Root addTempRoot(ACell spec, String name, String prefix, Path parent, boolean readOnly, AString description) throws IOException {
		String effPrefix = (prefix != null) ? prefix : ("covia-" + name + "-");
		Path tempDir = (parent != null)
			? Files.createTempDirectory(parent, effPrefix)
			: Files.createTempDirectory(effPrefix);
		Path real = tempDir.toRealPath();

		// Deleted when the root is discarded or, if the JVM exits first, by this
		// hook. File.deleteOnExit() can't handle non-empty directories.
		Thread cleanup = new Thread(() -> {
			try {
				if (Files.exists(real)) deleteRecursive(real);
			} catch (IOException e) {
				// Logger may already be shut down — fall back to stderr.
				System.err.println("FileAdapter: failed to clean up temp root '" + name
					+ "' at " + real + ": " + e.getMessage());
			}
		}, "FileAdapter-tempCleanup-" + name);
		Runtime.getRuntime().addShutdownHook(cleanup);

		log.info("FileAdapter: temp root '{}' -> {}{}", name, real, readOnly ? " (read-only)" : "");
		return new HostRoot(spec, real, readOnly, cleanup, description);
	}

	private Root addDLFSRoot(ACell spec, String name, String driveName, String subpath,
			boolean readOnly, AString description) {
		// Lookup is deferred — DLFSAdapter may register after FileAdapter.
		log.info("FileAdapter: root '{}' -> dlfs:{}{}{}", name, driveName,
			subpath == null ? "" : "/" + subpath,
			readOnly ? " (read-only)" : "");
		return new DLFSRoot(spec, driveName, subpath, readOnly, description);
	}

	// ==================== Path resolution ====================

	/**
	 * Resolves a user-supplied path inside a root's base. Rejects paths with any
	 * root component (absolute, drive-, or UNC-rooted) and resolutions that
	 * escape the base either lexically (after {@code normalize()}) or via
	 * symbolic links. The path is parsed against the base's own
	 * {@link java.nio.file.FileSystem}, so each provider keeps its separator
	 * conventions.
	 */
	private Path resolvePath(String rootName, String userPath, boolean mustExist,
			Path base) throws IOException {
		return FileOperations.resolve(base, userPath, "root '" + rootName + "'", mustExist);
	}

	/**
	 * A target checked for one ability on one request. Resolve again for a
	 * different action or caller. Check read-only policy before mutation and
	 * pass the original path through to the provider. The resource string is
	 * for capability checks and results, and parsing it again can change names.
	 *
	 * @param mayCreate whether a write was authorised to create the target. One
	 *        that was not was authorised at the target because it existed, so it
	 *        may only change it.
	 */
	record FileTarget(Path base, Path path, String resource,
			boolean readOnly, AMap<AString, ACell> locators, String rootName, boolean mayCreate) {}

	/** Whether a configured root is backed by this drive. */
	boolean usesDrive(String drive) {
		for (Root root : roots.values()) {
			if (root instanceof DLFSRoot dlfs && dlfs.driveName.equals(drive)) return true;
		}
		return false;
	}

	private DLFSAdapter requireDLFSAdapter() {
		AAdapter raw = engine.getAdapter("dlfs");
		if (!(raw instanceof DLFSAdapter dlfs)) {
			throw new UnavailableException("DLFS adapter is not available");
		}
		return dlfs;
	}

	/**
	 * Resolve and authorise either a configured root path or a canonical DLFS
	 * reference. DLFS-backed aliases retain their logical jail/read-only policy,
	 * but capabilities always name the underlying DID-scoped DLFS resource.
	 */
	private FileTarget resolveTarget(RequestContext ctx, String rootName, String userPath,
			AString ability, boolean mustExist) throws IOException {
		return resolveTarget(ctx, rootName, userPath, ability, mustExist,
			Capability.CRUD_WRITE.equals(ability));
	}

	/**
	 * @param creates whether the write may create what it names, and so is also
	 *        authorised where that changes a directory, and may create the drive
	 *        and subpath a DLFS-backed root names; false for a write that only
	 *        changes an entry, such as {@code setMetadata}
	 */
	private FileTarget resolveTarget(RequestContext ctx, String rootName, String userPath,
			AString ability, boolean mustExist, boolean creates) throws IOException {
		if (rootName == null || rootName.isEmpty()) {
			DLFSAdapter.AuthorisedPath target = requireDLFSAdapter()
				.resolveAuthorisedPath(ctx, userPath, ability, null, creates);
			if (target == null) {
				throw new InvalidInputException(
					"'root' is required unless 'path' is a dlfs/<drive>/... or DID-scoped DLFS reference");
			}
			if (mustExist && !Files.exists(target.path())) throw new NoSuchFileException(userPath);
			return new FileTarget(target.root(), target.path(), target.resource(),
				false, target.locators(), null, target.mayCreate());
		}

		Root root = roots.get(rootName);
		if (root == null) {
			// Authorise before reporting root configuration. Besides keeping the
			// point-of-action contract uniform, this avoids exposing configured root
			// names to callers whose scope cannot address the requested file resource.
			String requested = schemeResource("file", Strings.create(rootName),
				userPath != null ? Strings.create(userPath) : null);
			engine.requireAuthority(ctx, Strings.create(requested), ability);
			throw new InvalidInputException("Unknown root '" + rootName + "'");
		}
		if (root instanceof DLFSRoot dr) {
			String relative = joinDLFSPath(dr.subpath, userPath);
			String ref = "dlfs/" + dr.driveName + (relative.isEmpty() ? "" : "/" + relative);
			// The root names its drive and subpath, which count as present: a
			// write under them creates them as their owner. A read-only root is
			// never written, so it creates nothing.
			String rootRef = dr.readOnly ? null
				: "dlfs/" + dr.driveName + (dr.subpath == null ? "" : "/" + dr.subpath);
			DLFSAdapter.AuthorisedPath target = requireDLFSAdapter()
				.resolveAuthorisedPath(ctx, ref, ability, rootRef, creates);
			Path logicalBase = FileOperations.resolve(target.root(), dr.subpath,
				"DLFS root '" + rootName + "'", false);
			if (!target.path().startsWith(logicalBase)) {
				throw new InvalidInputException("Path escapes root '" + rootName + "': " + userPath);
			}
			if (mustExist && !Files.exists(target.path())) throw new NoSuchFileException(userPath);
			return new FileTarget(logicalBase, target.path(), target.resource(),
				root.readOnly, target.locators(), rootName, target.mayCreate());
		}

		Path base = ((HostRoot) root).canonical;
		// Resolve the lexical/jail target without observing target existence, then
		// authorise the canonical resource. Existence errors must not precede the
		// capability gate (or leak whether an inaccessible path exists).
		Path path = resolvePath(rootName, userPath, false, base);
		String resource = fileResource(rootName, base, path);
		engine.requireAuthority(ctx, Strings.create(resource), ability);
		// Creating an entry changes the directory that holds it, so a write that
		// creates is authorised there as well.
		boolean mayCreate = false;
		if (creates) {
			Path at = FileOperations.writeAuthority(base, path);
			mayCreate = !at.equals(path);
			if (mayCreate) {
				engine.requireAuthority(ctx, Strings.create(fileResource(rootName, base, at)), ability);
			}
		}
		if (mustExist && !Files.exists(path)) throw new NoSuchFileException(userPath);
		return new FileTarget(base, path, resource, root.readOnly, null, rootName, mayCreate);
	}

	private static String joinDLFSPath(String prefix, String path) {
		String p = path == null ? "" : path;
		while (p.startsWith("/")) p = p.substring(1);
		if (prefix == null || prefix.isEmpty()) return p;
		return p.isEmpty() ? prefix : prefix + "/" + p;
	}

	/** Refusal of a reference that names no folder on the venue's own disk. */
	public static final String NOT_A_HOST_FOLDER = "No such folder in a file root on the venue's disk: ";

	/** A folder inside a configured root on the venue's own disk, and whether that root is read-only. */
	public record HostFolder(Path path, boolean readOnly) {}

	/**
	 * The folder a {@code file://<root>/<path>} reference names, for an adapter
	 * that reads what is in it itself, once the caller is authorised to read it
	 * as by {@code file:read}. Keep the path inside trusted code: it carries no
	 * checks of its own.
	 *
	 * @throws NotFoundException if there is no such folder, or its root is a DLFS drive
	 */
	public HostFolder hostFolder(RequestContext ctx, AString ref) throws IOException {
		FileEndpoint endpoint = parseEndpoint(ref.toString(), null, null, "root", "ref");
		FileTarget target = resolveTarget(ctx, endpoint.rootName(), endpoint.path(), Capability.CRUD_READ, false);
		if (target.path() instanceof DLPath || !Files.isDirectory(target.path())) {
			throw new NotFoundException(NOT_A_HOST_FOLDER + ref, ref.toString());
		}
		return new HostFolder(target.path(), target.readOnly());
	}

	private Root requireRoot(String name) {
		Root r = roots.get(name);
		if (r == null) {
			throw new InvalidInputException("Unknown root '" + name + "'");
		}
		return r;
	}

	// ==================== Archive read-through (jdk.zipfs) ====================

	/** A resolved target: a plain filesystem path, or an entry inside a mounted
	 *  archive. {@link #close} releases the archive filesystem and its per-archive
	 *  lock when present; a plain path closes to nothing. */
	private record Resolved(FileTarget target, Path entryPath, FileSystem archiveFs,
			java.util.concurrent.locks.ReentrantLock lock) implements java.io.Closeable {
		Path path() { return entryPath != null ? entryPath : target.path(); }
		@Override public void close() throws IOException {
			try { if (archiveFs != null) archiveFs.close(); }
			finally { if (lock != null) lock.unlock(); }
		}
	}

	/** Per-archive mount lock — {@code jdk.zipfs} keys a FileSystem by the archive
	 *  path and rejects a second concurrent mount, so reads of the SAME archive
	 *  serialise while reads of different archives run in parallel. */
	private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>
		archiveLocks = new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Resolves a {@code (root, path)} pair, transparently descending into a
	 * zip/jar when the path carries a {@code !} archive-entry separator
	 * ({@code app.zip!/dir/file} — the standard jar-URL convention). The archive
	 * itself is resolved and jailed like any file and <b>must already exist</b>;
	 * it is mounted <b>existing-only</b> via {@code jdk.zipfs} (never created — a
	 * read of a missing archive fails, it does not fabricate one). The entry is
	 * jailed within the archive root. With no {@code !} this is a plain
	 * {@link #resolvePath} wrapped in a no-op {@link Resolved}.
	 *
	 * <p>Read-only: writing into an archive is not a {@code file:} side effect
	 * (see {@link #rejectArchiveEntry}); use the {@code archive} adapter.</p>
	 */
	private Resolved resolveEntry(RequestContext ctx, String rootName, String userPath,
			AString ability, boolean mustExist) throws IOException {
		int bang = archiveBang(userPath);
		if (bang < 0) {
			FileTarget target = resolveTarget(ctx, rootName, userPath, ability, mustExist);
			return new Resolved(target, null, null, null);
		}
		String archivePart = userPath.substring(0, bang);
		String entryPart = userPath.substring(bang + 1);

		// The archive must exist and be a regular file — never created here.
		FileTarget target = resolveTarget(ctx, rootName, archivePart, ability, true);
		Path archive = target.path();
		if (!Files.isRegularFile(archive)) {
			throw new InvalidInputException("Not an archive file: " + archivePart);
		}

		java.util.concurrent.locks.ReentrantLock lock = archiveLocks.computeIfAbsent(
			archive.toRealPath().toString(), k -> new java.util.concurrent.locks.ReentrantLock());
		lock.lock();
		FileSystem fs;
		try {
			// Existing-only mount: no {"create":"true"} env, so a non-zip or a
			// missing file fails here rather than fabricating an archive.
			fs = java.nio.file.FileSystems.newFileSystem(archive);
		} catch (Exception mountErr) {
			lock.unlock();
			throw new InvalidInputException("Not a readable zip/jar archive: " + archivePart
				+ " (" + mountErr.getClass().getSimpleName() + ")", mountErr);
		}
		try {
			Path zipRoot = fs.getRootDirectories().iterator().next();
			String stripped = entryPart;
			while (!stripped.isEmpty() && (stripped.charAt(0) == '/' || stripped.charAt(0) == '\\')) {
				stripped = stripped.substring(1);
			}
			Path entry = stripped.isEmpty() ? zipRoot : zipRoot.resolve(stripped).normalize();
			if (!entry.startsWith(zipRoot)) {
				throw new InvalidInputException("Path escapes archive '" + archivePart + "': " + entryPart);
			}
			if (mustExist && !Files.exists(entry)) {
				throw new NoSuchFileException(rootName + ":" + userPath);
			}
			return new Resolved(target, entry, fs, lock);
		} catch (RuntimeException | IOException e) {
			try { fs.close(); } catch (IOException ignored) { }
			lock.unlock();
			throw e;
		}
	}

	/** Recognised archive extensions whose {@code !} is an entry separator. */
	private static final String[] ARCHIVE_EXTS = { ".zip", ".jar" };

	/**
	 * Index of the archive-entry separator {@code !} in a path, but only when it
	 * immediately follows a recognised archive extension ({@code .zip}/{@code .jar},
	 * case-insensitive) — so a literal {@code !} in an ordinary filename is not
	 * mistaken for an archive descent. {@code !} is a jar-URL construct, not a
	 * file-path one, so plain {@code file:} paths keep it literal. Returns -1 when
	 * the path does not reference an archive entry.
	 */
	private static int archiveBang(String path) {
		if (path == null) return -1;
		String lower = path.toLowerCase(java.util.Locale.ROOT);
		int best = -1;
		for (String ext : ARCHIVE_EXTS) {
			int idx = lower.indexOf(ext + "!");
			if (idx >= 0) {
				int bang = idx + ext.length(); // the '!' sits right after the extension
				if (best < 0 || bang < best) best = bang;
			}
		}
		return best;
	}

	/** Rejects an archive-entry path ({@code x.zip!/…}) on a write-class op —
	 *  {@code file:} sees into archives read-only; mutate them via the archive adapter. */
	private static void rejectArchiveEntry(String pathArg, String verb) {
		if (archiveBang(pathArg) >= 0) {
			throw new InvalidInputException("Cannot " + verb + " an archive entry ('" + pathArg
				+ "') — file access to archives is read-only; use archive:zip / archive:extract");
		}
	}

	private void requireWritable(String rootName) {
		if (requireRoot(rootName).readOnly) {
			throw new InvalidInputException("Root '" + rootName + "' is read-only");
		}
	}

	private static void requireWritable(FileTarget target) {
		if (target.readOnly()) {
			throw new InvalidInputException("Root '" + target.rootName() + "' is read-only");
		}
	}

	/** Refuses a target that existed when authorised: an operation that only
	 *  creates never replaces, and was not authorised to create it again. */
	private static void requireNew(FileTarget target, String arg) throws FileAlreadyExistsException {
		if (!target.mayCreate()) throw new FileAlreadyExistsException(arg);
	}

	// ==================== Sibling-adapter API ====================
	// A single source of truth for the file roots, their jail and their
	// capabilities. Sibling adapters that operate on the same roots (e.g.
	// ArchiveAdapter) resolve through here rather than duplicating the root
	// config, the escape checks or the authorisation.

	/**
	 * Resolves and authorises a path in a configured root exactly as file
	 * operations do. Throws on an unknown root, a path that escapes the root
	 * (lexically or via a symlink), or a denied capability. A sibling adapter
	 * must also check {@link #requireWritableRoot} for mutations and honour
	 * {@code mayCreate} when opening the target.
	 *
	 * @param mustExist require the resolved path to exist (else {@link NoSuchFileException})
	 */
	FileTarget target(RequestContext ctx, String rootName, String userPath,
			AString ability, boolean mustExist) throws IOException {
		if (rootName == null || rootName.isEmpty()) {
			throw new InvalidInputException("'root' is required");
		}
		return resolveTarget(ctx, rootName, userPath, ability, mustExist);
	}

	/** True if the named root is read-only; throws if the root is unknown. */
	public boolean isReadOnlyRoot(String root) {
		return requireRoot(root).readOnly;
	}

	/** Throws if the named root is read-only or unknown. */
	public void requireWritableRoot(String root) {
		requireWritable(root);
	}

	// ==================== Invocation ====================

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String subOp = getSubOperation(meta);
		if (subOp == null) {
			return CompletableFuture.failedFuture(
				new InvalidDefinitionException("No file sub-operation specified"));
		}

		return CompletableFuture.supplyAsync(() -> {
			try {
				return dispatch(ctx, subOp, RT.castMap(input));
			} catch (IOException e) {
				throw FileOperations.failure(e);
			}
		}, VIRTUAL_EXECUTOR);
	}

	private ACell dispatch(RequestContext ctx, String subOp, AMap<AString, ACell> input) throws IOException {
		if (input == null) input = Maps.empty();

		// roots is the only op that does not require a root parameter.
		if ("roots".equals(subOp)) {
			engine.requireAuthority(ctx, Strings.create("file://"), Capability.CRUD_READ);
			return handleRoots();
		}

		return switch (subOp) {
			case "list"   -> handleList(ctx, input);
			case "tree"   -> handleTree(ctx, input);
			case "read"   -> handleRead(ctx, input);
			case "create" -> handleCreate(ctx, input);
			case "write"  -> handleWrite(ctx, input);
			case "append" -> handleAppend(ctx, input);
			case "move"   -> handleMove(ctx, input);
			case "copy"   -> handleCopy(ctx, input);
			case "delete" -> handleDelete(ctx, input);
			case "mkdir"  -> handleMkdir(ctx, input);
			case "stat"   -> handleStat(ctx, input);
			case "setMetadata" -> handleSetMetadata(ctx, input);
			default       -> throw new UnsupportedException("Unknown file operation: " + subOp);
		};
	}

	/** Canonical capability/result reference for a resolved file endpoint. */
	private static String fileResource(String rootName, Path base, Path target) {
		String relative = base.relativize(target).toString();
		String separator = base.getFileSystem().getSeparator();
		if (!"/".equals(separator)) relative = relative.replace(separator, "/");
		return schemeResource("file", Strings.create(rootName),
			Strings.create(relative));
	}

	// ==================== ContentProvider ====================

	/** Resolves the same canonical file://root/path reference emitted by file
	 * operations and used by capability resources. DLFS references deliberately
	 * remain owned by DLFSAdapter, including configured DLFS-backed aliases after
	 * this method resolves the alias through the normal file boundary. The compact
	 * file:/root/path spelling is an HTTP-safe input alias; results and capability
	 * resources remain canonical file:// references. */
	@Override
	public covia.venue.storage.ContentProvider.Resolved getContent(AString ref,
			RequestContext ctx) throws IOException {
		if (ref == null || !ref.toString().startsWith("file:/")) return null;
		FileEndpoint endpoint = parseEndpoint(ref.toString(), null, null, "root", "ref");
		try (Resolved resolved = resolveEntry(ctx, endpoint.rootName(), endpoint.path(),
				Capability.CRUD_READ, true)) {
			Path path = resolved.path();
			if (path instanceof DLPath file) {
				return new covia.venue.storage.ContentProvider.Resolved(
					FileOperations.dlfsContent(file, ref), MimeUtils.guessByName(endpoint.path()));
			}
			if (!Files.isRegularFile(path)) {
				throw new NotFoundException("No file at reference: " + ref, ref.toString());
			}
			covia.grid.AContent content;
			if (resolved.entryPath() != null) {
				// A zipfs entry cannot outlive the mounted filesystem.
				content = covia.grid.impl.BlobContent.of(
					convex.core.data.Blob.wrap(Files.readAllBytes(path)));
			} else {
				content = covia.grid.impl.PathContent.of(path);
			}
			return new covia.venue.storage.ContentProvider.Resolved(
				content, MimeUtils.guessByName(endpoint.path()));
		}
	}

	@Override
	public boolean putContent(AString ref, java.io.InputStream data, String contentType,
			RequestContext ctx) throws IOException {
		return writeContent(ref, data, ctx, false);
	}

	@Override
	public boolean createContent(AString ref, java.io.InputStream data, String contentType,
			RequestContext ctx) throws IOException {
		return writeContent(ref, data, ctx, true);
	}

	private boolean writeContent(AString ref, java.io.InputStream data, RequestContext ctx,
			boolean createOnly) throws IOException {
		if (ref == null || !ref.toString().startsWith("file:/")) return false;
		FileEndpoint endpoint = parseEndpoint(ref.toString(), null, null, "root", "ref");
		rejectArchiveEntry(endpoint.path(), "write");
		FileTarget target = resolveTarget(ctx, endpoint.rootName(), endpoint.path(),
			Capability.CRUD_WRITE, false);
		requireWritable(target);
		if (createOnly) requireNew(target, endpoint.path());
		FileOperations.writeFile(target.path(), createOnly || target.mayCreate(), !createOnly,
			data::transferTo);
		return true;
	}

	// ==================== Handlers ====================

	private ACell handleRoots() {
		AVector<ACell> out = Vectors.empty();
		for (var e : roots.entrySet()) {
			Root r = e.getValue();
			AMap<AString, ACell> entry = Maps.of(
				"name", e.getKey(),
				"path", r.displayPath(),
				"kind", r.kind(),
				"readOnly", CVMBool.create(r.readOnly)
			);
			if (r.description != null) {
				entry = entry.assoc(FIELD_DESCRIPTION, r.description);
			}
			out = out.conj(entry);
		}
		return Maps.of("roots", out);
	}

	private ACell handleList(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);
		try (Resolved r = resolveEntry(ctx, rootName, pathArg, Capability.CRUD_READ, true)) {
			return FileOperations.list(r.path());
		}
	}

	private ACell handleTree(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);
		try (Resolved r = resolveEntry(ctx, rootName, pathArg, Capability.CRUD_READ, true)) {
			return FileOperations.tree(r.path(), input);
		}
	}

	private ACell handleRead(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);
		String mode = stringArg(input, FIELD_MODE);
		if (mode == null || mode.isEmpty()) mode = "auto";

		try (Resolved r = resolveEntry(ctx, rootName, pathArg, Capability.CRUD_READ, true)) {
			AMap<AString, ACell> locators = r.entryPath() == null ? r.target().locators() : null;
			return FileOperations.read(r.path(), mode, locators, engine, input);
		}
	}

	private ACell handleWrite(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);
		rejectArchiveEntry(pathArg, "write");
		FileTarget target = resolveTarget(ctx, rootName, pathArg, Capability.CRUD_WRITE, false);
		requireWritable(target);
		return FileOperations.write(target.path(), input, engine, ctx, false, target.mayCreate());
	}

	private ACell handleCreate(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = FileOperations.createPath(input);
		rejectArchiveEntry(pathArg, "create");
		FileTarget target = resolveTarget(ctx, rootName, pathArg, Capability.CRUD_WRITE, false);
		requireWritable(target);
		AMap<AString, ACell> result = RT.ensureMap(
			FileOperations.create(target.path(), input, engine, ctx, target.mayCreate()));
		return result.assoc(Fields.REF, Strings.create(target.resource()));
	}

	private ACell handleAppend(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);
		rejectArchiveEntry(pathArg, "append to");
		FileTarget target = resolveTarget(ctx, rootName, pathArg, Capability.CRUD_WRITE, false);
		requireWritable(target);
		return FileOperations.write(target.path(), input, engine, ctx, true, target.mayCreate());
	}

	private ACell handleMove(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String fromArg = requiredStringArg(input, FIELD_FROM);
		String toArg = requiredStringArg(input, FIELD_TO);
		FileEndpoint sourceRef = parseEndpoint(fromArg,
			stringArg(input, FIELD_ROOT), null, "root", "from");
		FileEndpoint targetRef = parseEndpoint(toArg,
			stringArg(input, FIELD_TO_ROOT), sourceRef.rootName(), "toRoot", "to");
		rejectArchiveEntry(fromArg, "move");
		rejectArchiveEntry(toArg, "move to");

		// A move is a copy and a delete: the source is read, then removed.
		resolveTarget(ctx, sourceRef.rootName(), sourceRef.path(), Capability.CRUD_READ, false);
		FileTarget sourceTarget = resolveTarget(ctx, sourceRef.rootName(), sourceRef.path(),
			Capability.CRUD_DELETE, false);
		FileTarget destinationTarget = resolveTarget(ctx, targetRef.rootName(), targetRef.path(),
			Capability.CRUD_WRITE, false);
		requireWritable(sourceTarget);
		requireWritable(destinationTarget);
		requireNew(destinationTarget, toArg);
		Path source = sourceTarget.path();
		Path target = destinationTarget.path();
		requireRelocatableEndpoints(sourceTarget.base(), destinationTarget.base(),
			source, target, fromArg, toArg);

		// Direct NIO dispatch: same-provider implementations keep their native fast
		// path; cross-provider behavior (including atomicity) belongs to the providers.
		Files.move(source, target);
		return Maps.of(
			"moved", CVMBool.TRUE,
			"from", sourceTarget.resource(),
			"to", destinationTarget.resource()
		);
	}

	private ACell handleCopy(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String fromArg = requiredStringArg(input, FIELD_FROM);
		String toArg = requiredStringArg(input, FIELD_TO);
		FileEndpoint sourceRef = parseEndpoint(fromArg,
			stringArg(input, FIELD_ROOT), null, "root", "from");
		FileEndpoint targetRef = parseEndpoint(toArg,
			stringArg(input, FIELD_TO_ROOT), sourceRef.rootName(), "toRoot", "to");
		rejectArchiveEntry(fromArg, "copy");
		rejectArchiveEntry(toArg, "copy to");

		FileTarget sourceTarget = resolveTarget(ctx, sourceRef.rootName(), sourceRef.path(),
			Capability.CRUD_READ, false);
		FileTarget destinationTarget = resolveTarget(ctx, targetRef.rootName(), targetRef.path(),
			Capability.CRUD_WRITE, false);
		// A read-only source is valid for copy; only the destination is mutated.
		requireWritable(destinationTarget);
		requireNew(destinationTarget, toArg);
		Path source = sourceTarget.path();
		Path target = destinationTarget.path();
		requireRelocatableEndpoints(sourceTarget.base(), destinationTarget.base(),
			source, target, fromArg, toArg);

		// Direct NIO dispatch, never a Covia/model-context byte round-trip.
		Files.copy(source, target);
		return Maps.of(
			"copied", CVMBool.TRUE,
			"from", sourceTarget.resource(),
			"to", destinationTarget.resource()
		);
	}

	/** Shared validation for move/copy before invoking the filesystem provider. */
	private static void requireRelocatableEndpoints(Path sourceBase, Path targetBase,
			Path source, Path target,
			String fromArg, String toArg) throws IOException {
		if (source.equals(sourceBase) || target.equals(targetBase)) {
			throw new InvalidInputException("Refusing to move or copy the root itself");
		}
		// Compare names on one handle. The provider receives the original authorised
		// paths and recognises the same working drive across independent lookups.
		if (source instanceof DLPath from && target instanceof DLPath to) {
			DLPath local = from.getFileSystem().localPath(to);
			if (local != null) target = local;
		}
		if (source.equals(target)) {
			throw new InvalidInputException("Source and destination are the same path: " + fromArg);
		}
		if (!Files.exists(source)) {
			throw new NoSuchFileException(fromArg);
		}
		Path parent = target.getParent();
		if (parent == null || !Files.isDirectory(parent)) {
			throw new NoSuchFileException("Destination parent does not exist: " + toArg);
		}
		if (source.getFileSystem() == target.getFileSystem()
				&& Files.isDirectory(source) && target.startsWith(source)) {
			throw new InvalidInputException(
				"Cannot move or copy a directory into itself: " + toArg);
		}
	}

	/** A parsed endpoint: configured root name plus path relative to that root. */
	private record FileEndpoint(String rootName, String path) {}

	/**
	 * Parses a relative endpoint or {@code file://<root>/<path>} reference. The
	 * compact {@code file:/<root>/<path>} HTTP transport spelling is equivalent.
	 * An explicitly supplied root must agree with a qualified reference; a
	 * fallback is used only for an unqualified value.
	 */
	private static FileEndpoint parseEndpoint(String value, String explicitRoot,
			String fallbackRoot, String rootField, String endpointField) {
		if (value.startsWith("file:/")) {
			int prefixLength = value.startsWith("file://")
				? "file://".length() : "file:/".length();
			String rest = value.substring(prefixLength);
			int slash = rest.indexOf('/');
			String qualifiedRoot = (slash >= 0) ? rest.substring(0, slash) : rest;
			String path = (slash >= 0) ? rest.substring(slash + 1) : "";
			if (qualifiedRoot.isEmpty()) {
				throw new InvalidInputException(
					"'" + endpointField + "' file reference is missing a root");
			}
			if (explicitRoot != null && !explicitRoot.equals(qualifiedRoot)) {
				throw new InvalidInputException("'" + rootField + "' (" + explicitRoot
					+ ") conflicts with '" + endpointField + "' root " + qualifiedRoot);
			}
			return new FileEndpoint(qualifiedRoot, path);
		}
		if (value.startsWith("dlfs/") || value.startsWith("dlfs://")
				|| (value.startsWith("did:") && value.contains("/dlfs/"))) {
			if (explicitRoot != null) {
				throw new InvalidInputException("'" + rootField
					+ "' cannot be combined with a canonical DLFS reference in '" + endpointField + "'");
			}
			return new FileEndpoint(null, value);
		}
		if (value.contains("://")) {
			throw new InvalidInputException(
				"'" + endpointField + "' must be relative or use file://<root>/<path>");
		}
		String root = (explicitRoot != null) ? explicitRoot : fallbackRoot;
		if (root == null || root.isEmpty()) {
			throw new InvalidInputException("'" + rootField + "' is required when '"
				+ endpointField + "' is not a file:// reference");
		}
		return new FileEndpoint(root, value);
	}

	private ACell handleDelete(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);
		rejectArchiveEntry(pathArg, "delete");
		FileTarget target = resolveTarget(ctx, rootName, pathArg, Capability.CRUD_DELETE, false);
		requireWritable(target);
		return FileOperations.delete(target.path(), target.base(), input);
	}

	private ACell handleMkdir(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);
		rejectArchiveEntry(pathArg, "create");
		FileTarget target = resolveTarget(ctx, rootName, pathArg, Capability.CRUD_WRITE, false);
		requireWritable(target);
		return FileOperations.mkdir(target.path(), input, target.mayCreate());
	}

	private ACell handleStat(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);

		try (Resolved r = resolveEntry(ctx, rootName, pathArg, Capability.CRUD_READ, false)) {
			return FileOperations.stat(r.path(), r.target().readOnly());
		}
	}

	private ACell handleSetMetadata(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String rootName = stringArg(input, FIELD_ROOT);
		String pathArg = stringArg(input, FIELD_PATH);
		rejectArchiveEntry(pathArg, "set metadata on");
		ACell metadata = DLFSAdapter.metadataArg(input);
		// It changes an entry that exists, so it creates nothing, a root's drive included
		FileTarget target = resolveTarget(ctx, rootName, pathArg, Capability.CRUD_WRITE, true, false);
		requireWritable(target);
		return FileOperations.setMetadata(target.path(), metadata);
	}

	// ==================== Helpers ====================

	private static String stringArg(AMap<AString, ACell> input, AString key) {
		AString v = RT.ensureString(input.get(key));
		return (v == null) ? null : v.toString();
	}

	private static String requiredStringArg(AMap<AString, ACell> input, AString key) {
		String value = stringArg(input, key);
		if (value == null || value.isEmpty()) {
			throw new InvalidInputException("'" + key + "' is required");
		}
		return value;
	}

	private static void deleteRecursive(Path dir) throws IOException {
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path child : stream) {
				if (Files.isDirectory(child) && !Files.isSymbolicLink(child)) {
					deleteRecursive(child);
				} else {
					Files.delete(child);
				}
			}
		}
		Files.delete(dir);
	}
}
