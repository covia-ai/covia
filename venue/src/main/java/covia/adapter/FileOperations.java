package covia.adapter;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.zip.ZipException;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.lattice.fs.ConditionFailedException;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSCondition;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLFileWriter;
import convex.lattice.fs.DLPath;
import convex.lattice.fs.impl.DLFSFileAttributes;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnsupportedException;
import covia.grid.impl.BlobContent;
import covia.utils.MimeUtils;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Backend-neutral implementation of the filesystem operations shared by the
 * {@code file}, {@code dlfs}, and {@code vault} adapters.
 *
 * <p>This class deliberately contains no capability or ownership policy. An
 * adapter first authorises and resolves a target, then calls these methods on
 * the resulting {@link Path}. This keeps host-root policy, DLFS DID ownership,
 * and the Vault drive binding at their proper adapter boundaries while making
 * the observable file semantics identical.</p>
 *
 * <p>Keep the caller's context for any input content lookup. The destination
 * may be mounted with another user's signing key. For writes, preserve the
 * adapter's create and replace permissions through to the provider's check
 * at commit, even if the file changes during streaming.</p>
 */
public final class FileOperations {

	private static final AString FIELD_CONTENT = Strings.intern("content");
	private static final AString FIELD_VALUE = Strings.intern("value");
	private static final AString FIELD_BYTES = Strings.intern("bytes");
	private static final AString FIELD_ASSET = Strings.intern("asset");
	private static final AString FIELD_CONTENT_REF = Strings.intern("contentRef");
	private static final AString FIELD_PARENTS = Strings.intern("parents");
	private static final AString FIELD_RECURSIVE = Strings.intern("recursive");
	private static final AString DIRECTORY_CHANGED_WARNING = Strings.intern(
		"Directory changed during traversal; one or more entries disappeared and were omitted,"
		+ " so this result is not a complete snapshot.");

	private static final String NOT_DIRECTORY = "Not a directory: ";
	private static final String NOT_FILE = "Not a regular file: ";
	private static final String NO_WRITE_MODE = "A file write must allow creation or replacement";
	private static final String NO_DLFS_FILE = "No file at DLFS path: ";
	private static final int MAX_DEPTH_CAP = 10;
	private static final int MAX_ENTRIES_CAP = 5000;

	/** Refusal of a write to a symbolic link; the link's name follows. */
	static final String WRITE_TO_LINK = "A write does not follow a symbolic link at the file's own path: ";

	private FileOperations() {}

	/**
	 * An IO failure as the Covia type for what it says about the request. A
	 * missing file is not found, and an existing file where a new one would go
	 * conflicts with it. Deleting a non-empty directory without
	 * {@code recursive}, a path through a file and a file that is not a
	 * readable archive are bad input. A file the system will not open is the
	 * operator's setup. Anything else is a venue fault.
	 */
	static RuntimeException failure(IOException e) {
		if (e instanceof NoSuchFileException missing) {
			return new NotFoundException(e.getMessage(), missing.getFile());
		}
		if (e instanceof FileAlreadyExistsException) return new ConflictException(e.getMessage());
		if (e instanceof DirectoryNotEmptyException || e instanceof NotDirectoryException
				|| e instanceof ZipException) {
			return new InvalidInputException(e.getMessage(), e);
		}
		if (e instanceof AccessDeniedException) return new ConfigurationException(e.getMessage(), e);
		return new UncheckedIOException(e.getMessage(), e);
	}

	@FunctionalInterface
	interface AttributeReader {
		BasicFileAttributes read(Path path) throws IOException;
	}

	/**
	 * Resolve a caller path inside a filesystem root. Leading separators mean
	 * "from this logical root", never the provider root. Absolute paths, lexical
	 * escapes, and host-filesystem symlink escapes are rejected.
	 */
	static Path resolve(Path base, String userPath, String rootLabel, boolean mustExist)
			throws IOException {
		if (userPath == null || userPath.isEmpty()) return base;

		String stripped = userPath;
		while (!stripped.isEmpty()
				&& (stripped.charAt(0) == '/' || stripped.charAt(0) == '\\')) {
			stripped = stripped.substring(1);
		}
		if (stripped.isEmpty()) return base;

		Path relative;
		try {
			relative = base.getFileSystem().getPath(stripped);
		} catch (InvalidPathException e) {
			throw new InvalidInputException(
				"Invalid path '" + userPath + "': " + e.getReason(), e);
		}
		if (relative.isAbsolute() || relative.getRoot() != null) {
			throw new InvalidInputException(
				"Path must be relative to '" + rootLabel + "': " + userPath);
		}

		Path target = base.resolve(relative).normalize();
		if (!target.startsWith(base)) {
			throw new InvalidInputException(
				"Path escapes '" + rootLabel + "': " + userPath);
		}

		if (base.getFileSystem() == java.nio.file.FileSystems.getDefault()) {
			Path probe = target;
			while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
				probe = probe.getParent();
			}
			if (probe == null) {
				throw new IOException("No accessible ancestor for path: " + userPath);
			}
			Path realBase = base.toRealPath();
			Path realProbe = probe.toRealPath();
			if (!realProbe.startsWith(realBase)) {
				throw new InvalidInputException(
					"Path escapes '" + rootLabel + "' through a symbolic link: " + userPath);
			}
		}

		if (mustExist && !Files.exists(target)) throw new NoSuchFileException(userPath);
		return target;
	}

	static ACell list(Path dir) throws IOException {
		return list(dir, child -> Files.readAttributes(child, BasicFileAttributes.class));
	}

	static ACell list(Path dir, AttributeReader attributeReader) throws IOException {
		return withDirectory(dir, root -> listEntries(root, attributeReader));
	}

	@FunctionalInterface
	private interface DirectoryRead {
		ACell read(Path root) throws IOException;
	}

	/** A DLFS traversal must see the same directory version for names, attributes and descendants. */
	private static ACell withDirectory(Path dir, DirectoryRead read) throws IOException {
		if (dir instanceof DLPath path) {
			var directory = path.getFileSystem().entry(path);
			if (directory == null || !directory.isDirectory()) throw new InvalidInputException(NOT_DIRECTORY + dir);
			// The upstream NIO view walks just this immutable subtree on demand.
			try (var view = DLFS.mount(() -> directory)) {
				return read.read(view.getRoot());
			}
		}
		if (!Files.isDirectory(dir)) throw new InvalidInputException(NOT_DIRECTORY + dir);
		return read.read(dir);
	}

	private static ACell listEntries(Path dir, AttributeReader attributeReader) throws IOException {
		AVector<ACell> entries = Vectors.empty();
		boolean changed = false;
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path child : stream) {
				BasicFileAttributes attrs;
				try {
					attrs = attributeReader.read(child);
				} catch (NoSuchFileException e) {
					changed = true;
					continue;
				}
				String type = attrs.isDirectory() ? "directory"
					: attrs.isRegularFile() ? "file"
					: attrs.isSymbolicLink() ? "symlink" : "other";
				Path name = child.getFileName();
				entries = entries.conj(Maps.of(
					"name", name != null ? name.toString() : child.toString(),
					"type", type,
					"size", CVMLong.create(attrs.size()),
					"modified", CVMLong.create(attrs.lastModifiedTime().toMillis())
				));
			}
		}
		AMap<AString, ACell> result = Maps.of("entries", entries);
		if (changed) result = result.assoc(Fields.WARNINGS, Vectors.of(DIRECTORY_CHANGED_WARNING));
		return result;
	}

	static ACell tree(Path dir, AMap<AString, ACell> input) throws IOException {
		return tree(dir, input,
			child -> Files.readAttributes(child, BasicFileAttributes.class));
	}

	static ACell tree(Path dir, AMap<AString, ACell> input,
			AttributeReader attributeReader) throws IOException {
		return withDirectory(dir, root -> treeEntries(root, input, attributeReader));
	}

	private static ACell treeEntries(Path dir, AMap<AString, ACell> input,
			AttributeReader attributeReader) throws IOException {
		int maxDepth = boundedInt(input, "maxDepth", 3, 1, MAX_DEPTH_CAP);
		int maxEntries = boundedInt(input, "maxEntries", 500, 1, MAX_ENTRIES_CAP);
		AString infoCell = RT.ensureString(input.get(Strings.create("info")));
		TreeState state = new TreeState();
		walkTree(dir, 0, maxDepth, maxEntries,
			infoCell != null ? infoCell.toString() : null, state, attributeReader);
		AMap<AString, ACell> result = Maps.of("tree", state.out.toString(),
			"truncated", CVMBool.create(state.truncated));
		if (state.changed) {
			result = result.assoc(Fields.WARNINGS, Vectors.of(DIRECTORY_CHANGED_WARNING));
		}
		return result;
	}

	private static final class TreeState {
		final StringBuilder out = new StringBuilder();
		int entries;
		boolean truncated;
		boolean changed;
	}

	private static void walkTree(Path dir, int depth, int maxDepth, int maxEntries,
			String info, TreeState state, AttributeReader attributeReader) throws IOException {
		List<Path> children = new ArrayList<>();
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path child : stream) children.add(child);
		}
		children.sort((a, b) -> displayName(a).compareToIgnoreCase(displayName(b)));
		for (Path child : children) {
			if (state.entries >= maxEntries) {
				state.truncated = true;
				return;
			}
			BasicFileAttributes attrs;
			try {
				attrs = attributeReader.read(child);
			} catch (NoSuchFileException e) {
				state.changed = true;
				continue;
			}
			state.entries++;
			for (int i = 0; i < depth; i++) state.out.append('\t');
			state.out.append(displayName(child));
			if (attrs.isDirectory()) {
				state.out.append("/\n");
				if (depth + 1 < maxDepth) {
					try {
						walkTree(child, depth + 1, maxDepth, maxEntries,
							info, state, attributeReader);
					} catch (NoSuchFileException e) {
						state.changed = true;
					}
					if (state.truncated) return;
				}
			} else {
				if ("size".equals(info) && attrs.isRegularFile()) {
					state.out.append(" (").append(humanSize(attrs.size())).append(')');
				}
				state.out.append('\n');
			}
		}
	}

	private static String displayName(Path path) {
		Path name = path.getFileName();
		return name != null ? name.toString() : path.toString();
	}

	/**
	 * Reads a file as {@code mode} asks.
	 *
	 * @param locators the fields that say where the bytes are found, which an
	 *        {@code auto} read of a binary file answers in place of the bytes;
	 *        null to answer the bytes inline
	 * @param engine with {@code input}, serves {@code mode: "extract"}: the venue's
	 *        {@link TextExtractor} and the read's {@code pages} and
	 *        {@code maxChars} options
	 */
	static ACell read(Path file, String mode, AMap<AString, ACell> locators, Engine engine,
			AMap<AString, ACell> input) throws IOException {
		// Inline responses need the bytes. Content references retain the blob and stream it instead.
		byte[] bytes;
		if (file instanceof DLPath path) {
			ABlob data = fileData(path);
			if (data == null) throw new InvalidInputException(NOT_FILE + file);
			bytes = data.getBytes();
		} else {
			if (!Files.isRegularFile(file)) throw new InvalidInputException(NOT_FILE + file);
			bytes = Files.readAllBytes(file);
		}
		return content(displayName(file), bytes, mode, locators, engine, input);
	}

	/**
	 * A file's bytes as {@code mode} asks, for an adapter that holds the file
	 * itself, such as one inside a Git repository. It answers as
	 * {@code file:read} and {@code dlfs:read} do.
	 *
	 * @param name the file's name, from which its type is guessed
	 * @param locators as for {@link #read}
	 * @param engine with {@code input}, serves {@code mode: "extract"}, as for {@link #read}
	 */
	public static ACell content(String name, byte[] bytes, String mode, AMap<AString, ACell> locators,
			Engine engine, AMap<AString, ACell> input) throws IOException {
		String mime = MimeUtils.guess(name, bytes);
		CVMLong size = CVMLong.create(bytes.length);
		String effectiveMode = (mode == null || mode.isEmpty()) ? "auto" : mode;

		return switch (effectiveMode) {
			case "text" -> {
				if (!looksLikeText(bytes)) throw new InvalidInputException("File is not valid UTF-8 text");
				yield Maps.of("content", new String(bytes, StandardCharsets.UTF_8),
					"encoding", "utf-8", "size", size, "mime", mime);
			}
			case "bytes" -> Maps.of("content", Base64.getEncoder().encodeToString(bytes),
				"encoding", "base64", "size", size, "mime", mime);
			case "json" -> {
				try {
					yield Maps.of("value", JSON.parse(new String(bytes, StandardCharsets.UTF_8)),
						"size", size, "mime", mime);
				} catch (Exception e) {
					throw new InvalidInputException("File is not valid JSON: " + e.getMessage(), e);
				}
			}
			case "auto" -> {
				if (looksLikeText(bytes)) {
					yield Maps.of("content", new String(bytes, StandardCharsets.UTF_8),
						"encoding", "utf-8", "size", size, "mime", mime);
				}
				if (locators != null) {
					yield locators.merge(Maps.of("encoding", "binary", "size", size, "mime", mime));
				}
				yield Maps.of("content", Base64.getEncoder().encodeToString(bytes),
					"encoding", "base64", "size", size, "mime", mime);
			}
			case "extract" -> extract(bytes, name, mime, size, engine, input);
			default -> throw new InvalidInputException(
				"Unknown mode '" + effectiveMode + "'. Expected: auto, text, bytes, json, extract");
		};
	}

	/**
	 * {@code mode: "extract"} — the readable text of a document, through the
	 * venue's {@link TextExtractor} (the {@code documents} adapter of the
	 * covia-documents module). Without one the read fails naming the module:
	 * a PDF as {@code text} is garbage and as {@code bytes} is useless to a
	 * model, and neither should pass for a successful read.
	 */
	static ACell extract(byte[] bytes, String name, String mime, CVMLong size,
			Engine engine, AMap<AString, ACell> input) throws IOException {
		TextExtractor extractor = (engine != null) ? engine.findAdapter(TextExtractor.class) : null;
		if (extractor == null) {
			throw new UnsupportedException("mode 'extract' needs the documents module (covia-documents), "
				+ "which is not loaded on this venue — read the file with mode 'bytes', or ask the operator "
				+ "to load the module");
		}
		if (!extractor.supports(mime, name)) {
			throw new UnsupportedException("No text extractor for " + name + " (" + mime
				+ "); supported: " + extractor.supported());
		}
		CVMLong max = (input != null) ? RT.ensureLong(input.get(TextExtractor.K_MAX_CHARS)) : null;
		Integer[] pages = TextExtractor.parsePages((input != null) ? input.get(TextExtractor.K_PAGES) : null);
		TextExtractor.Extraction extraction = extractor.extract(new TextExtractor.Request(
			bytes, name, mime, (max != null) ? (int) max.longValue() : 0,
			(pages != null) ? pages[0] : null, (pages != null) ? pages[1] : null));
		return extraction.toCell(mime, size.longValue());
	}

	/**
	 * @param mayCreate whether the write was authorised to create the file; one
	 *        that was not only changes a file that still exists
	 */
	static ACell write(Path file, AMap<AString, ACell> input, Engine engine,
			RequestContext assetCtx, boolean append, boolean mayCreate) throws IOException {
		Path parent = file.getParent();
		if (parent != null && !Files.isDirectory(parent)) {
			throw new NoSuchFileException("Parent directory does not exist: " + parent);
		}
		boolean existed = exists(file);
		long count = writeInput(file, input, engine, assetCtx, append, mayCreate);
		return Maps.of(append ? "appended" : "written", CVMLong.create(count),
			"created", CVMBool.create(!existed));
	}

	/**
	 * Creates a new file from the standard asset content descriptor. Unlike
	 * {@link #write}, this is atomic create-only: an existing target is never
	 * replaced. The descriptor is resolved by {@link Engine#resolveContentBlock}
	 * so inline, content-addressed and referenced content behave exactly as they
	 * do on asset metadata.
	 */
	static ACell create(Path file, AMap<AString, ACell> input, Engine engine,
			RequestContext ctx, boolean mayCreate) throws IOException {
		// Authorised only to change it, so the file existed: create never replaces
		if (!mayCreate) throw new FileAlreadyExistsException(file.toString());
		Path parent = file.getParent();
		if (parent != null && !Files.isDirectory(parent)) {
			throw new NoSuchFileException("Parent directory does not exist: " + parent);
		}
		ACell block = input.get(FIELD_CONTENT);
		covia.venue.storage.ContentProvider.Resolved resolved =
			engine.resolveContentBlock(block, ctx);
		if (resolved == null && contentBlockHasLocator(block)) {
			throw new NotFoundException("Content descriptor did not resolve any data",
				stringAt(block, Fields.REF));
		}

		long count;
		try (InputStream is = resolved != null
				? resolved.content().getInputStream() : InputStream.nullInputStream()) {
			count = writeFile(file, true, false, is::transferTo);
		}
		AMap<AString, ACell> result = Maps.of(
			"written", CVMLong.create(count), "created", CVMBool.TRUE);
		String contentType = resolved != null ? resolved.contentType()
			: stringAt(block, Fields.CONTENT_TYPE);
		if (contentType != null) {
			result = result.assoc(Fields.CONTENT_TYPE,
				Strings.create(contentType));
		}
		return result;
	}

	private static boolean contentBlockHasLocator(ACell block) {
		if (block == null) return false;
		return RT.getIn(block, Fields.INLINE) != null
			|| RT.getIn(block, Fields.REF) != null
			|| RT.getIn(block, Strings.intern("dlfs")) != null
			|| RT.getIn(block, Fields.SHA256) != null;
	}

	private static String stringAt(ACell value, AString field) {
		if (value == null) return null;
		AString string = RT.ensureString(RT.getIn(value, field));
		return string != null ? string.toString() : null;
	}

	/** Explicit path wins; otherwise content.fileName supplies the target name. */
	static String createPath(AMap<AString, ACell> input) {
		ACell pathCell = input.get(Fields.PATH);
		if (pathCell != null) {
			AString path = RT.ensureString(pathCell);
			if (path == null) throw new InvalidInputException("path must be a string");
			return path.toString();
		}
		AString fileName = RT.ensureString(RT.getIn(input, Fields.CONTENT, Fields.FILE_NAME));
		if (fileName == null || fileName.isEmpty()) {
			throw new InvalidInputException(
				"path is required unless content.fileName supplies it");
		}
		return fileName.toString();
	}

	private static long writeInput(Path target, AMap<AString, ACell> input,
			Engine engine, RequestContext assetCtx, boolean append, boolean create) throws IOException {
		try (InputStream is = inputContent(input, engine, assetCtx)) {
			return writeOrAppend(target, append, create, is::transferTo);
		}
	}

	/**
	 * The content a write's input supplies, in exactly one of {@code content},
	 * {@code value}, {@code bytes} and {@code contentRef}. A reference is
	 * resolved under the caller's own authority. The caller closes the stream.
	 */
	public static InputStream inputContent(AMap<AString, ACell> input, Engine engine,
			RequestContext assetCtx) throws IOException {
		AString content = RT.ensureString(input.get(FIELD_CONTENT));
		boolean hasValue = input.containsKey(FIELD_VALUE);
		AString bytesB64 = RT.ensureString(input.get(FIELD_BYTES));
		AString contentRef = RT.ensureString(input.get(FIELD_CONTENT_REF));
		AString legacyAssetRef = RT.ensureString(input.get(FIELD_ASSET));
		if (contentRef != null && legacyAssetRef != null && !contentRef.equals(legacyAssetRef)) {
			throw new InvalidInputException("contentRef conflicts with legacy 'asset'");
		}
		if (contentRef == null) contentRef = legacyAssetRef;
		int supplied = (content != null ? 1 : 0) + (hasValue ? 1 : 0)
			+ (bytesB64 != null ? 1 : 0) + (contentRef != null ? 1 : 0);
		if (supplied != 1) {
			throw new InvalidInputException(supplied == 0
				? "Exactly one of 'content' (UTF-8 text), 'value' (JSON), 'bytes' (base64), or 'contentRef' is required"
				: "Only one of 'content', 'value', 'bytes', or 'contentRef' may be supplied");
		}

		if (contentRef != null) {
			covia.venue.storage.ContentProvider.Resolved resolved =
				engine.resolveContent(contentRef, assetCtx);
			if (resolved == null) throw new NotFoundException("No content at ref: " + contentRef,
				contentRef.toString());
			return resolved.content().getInputStream();
		}

		byte[] data;
		if (content != null) data = content.toString().getBytes(StandardCharsets.UTF_8);
		else if (bytesB64 != null) data = Base64.getDecoder().decode(bytesB64.toString());
		else data = JSON.print(input.get(FIELD_VALUE)).toString().getBytes(StandardCharsets.UTF_8);
		return new java.io.ByteArrayInputStream(data);
	}

	/** Appends to a file as the content arrives, or writes it whole as {@link #writeFile} does. */
	private static long writeOrAppend(Path target, boolean append, boolean create,
			ContentWriter content) throws IOException {
		if (!append) return writeFile(target, create, true, content);
		try (OutputStream out = openToWrite(target,
				writeOptions(target, StandardOpenOption.APPEND, create))) {
			return content.write(out);
		}
	}

	/**
	 * Opens a file to write without following a link at its own path, which
	 * the options name for a host file. A path checked inside its root then
	 * cannot lead outside it through a link there, whether that link points
	 * outside, at nothing yet, or was put there after the check. Writing to a
	 * link is refused as bad input.
	 */
	private static OutputStream openToWrite(Path target, java.nio.file.OpenOption[] options)
			throws IOException {
		try {
			return Files.newOutputStream(target, options);
		} catch (IOException e) {
			// Linux reports the link as a plain IOException, not a FileSystemException.
			// A new file conflicts with a link as with any existing entry.
			if (!(e instanceof FileAlreadyExistsException) && Files.isSymbolicLink(target)) {
				throw new InvalidInputException(WRITE_TO_LINK + target.getFileName(), e);
			}
			throw e;
		}
	}

	/** Writes a file's content to the stream it is given, returning the bytes written. */
	@FunctionalInterface
	interface ContentWriter {
		long write(OutputStream out) throws IOException;
	}

	/**
	 * Writes a whole file. On a DLFS drive the file changes in one update, made
	 * only once {@code content} has finished: readers see the old file or the
	 * new one, and content that fails part-way leaves the drive as it was.
	 * Elsewhere the file is written as the content arrives, never through a
	 * link at its own path. {@code content} may close the stream it is given.
	 *
	 * @param create whether a missing file may be created
	 * @param replace whether an existing file may be replaced; if not, only a
	 *        new file is created, and {@code create} must be true
	 * @return the bytes {@code content} wrote
	 * @throws FileAlreadyExistsException if a directory is at the target, or a
	 *         file that may not be replaced
	 * @throws NoSuchFileException if the file is missing and may not be created,
	 *         or its directory is missing
	 */
	static long writeFile(Path target, boolean create, boolean replace,
			ContentWriter content) throws IOException {
		if (!create && !replace) throw new IllegalArgumentException(NO_WRITE_MODE);
		if (!(target instanceof DLPath file)) {
			try (OutputStream out = openToWrite(target, replace
					? writeOptions(target, StandardOpenOption.TRUNCATE_EXISTING, create)
					: createOptions(target))) {
				return content.write(out);
			}
		}
		DLFileSystem fs = file.getFileSystem();
		DLFSCondition allowed;
		if (!replace) allowed = DLFSCondition.ABSENT;
		else if (!create) allowed = DLFSCondition.REGULAR_FILE;
		else allowed = DLFSCondition.ABSENT_OR_REGULAR_FILE;
		try (DLFileWriter writer = fs.newWriter(file, allowed)) {
			long written = content.write(new FilterOutputStream(writer) {
				@Override public void write(byte[] b, int off, int len) throws IOException {
					out.write(b, off, len);
				}
				// Closing would discard the content before it is committed
				@Override public void close() throws IOException {
					flush();
				}
			});
			writer.commit();
			return written;
		} catch (ConditionFailedException e) {
			if (e.wasAbsent()) throw new NoSuchFileException(target.toString());
			throw new FileAlreadyExistsException(target.toString());
		}
	}

	/** Options to write a file in {@code mode}, creating it only when {@code create}. */
	private static java.nio.file.OpenOption[] writeOptions(Path target,
			StandardOpenOption mode, boolean create) {
		java.util.List<java.nio.file.OpenOption> options = new java.util.ArrayList<>(
			java.util.List.of(mode, StandardOpenOption.WRITE));
		if (create) options.add(StandardOpenOption.CREATE);
		if (target.getFileSystem() == java.nio.file.FileSystems.getDefault()) {
			options.add(LinkOption.NOFOLLOW_LINKS);
		}
		return options.toArray(java.nio.file.OpenOption[]::new);
	}

	private static java.nio.file.OpenOption[] createOptions(Path target) {
		if (target.getFileSystem() == java.nio.file.FileSystems.getDefault()) {
			return new java.nio.file.OpenOption[] {
				StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
				LinkOption.NOFOLLOW_LINKS
			};
		}
		return new java.nio.file.OpenOption[] {
			StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE
		};
	}

	/**
	 * Where a write at {@code target} is authorised: the target when it exists,
	 * otherwise the nearest existing directory above it, because creating an
	 * entry changes the directory that holds it. {@code base}, the root the
	 * target was resolved in, is always present.
	 */
	static Path writeAuthority(Path base, Path target) {
		Path at = target;
		while (!at.equals(base) && !exists(at)) at = at.getParent();
		return at;
	}

	/**
	 * @param mayCreate whether the write was authorised to create; one that
	 *        was not refuses a target that has gone since it was authorised
	 */
	static ACell mkdir(Path target, AMap<AString, ACell> input, boolean mayCreate) throws IOException {
		boolean existed = Files.exists(target);
		if (existed) {
			if (!Files.isDirectory(target)) {
				throw new ConflictException("Path exists and is not a directory: " + target);
			}
		} else if (!mayCreate) {
			throw new NoSuchFileException(target.toString());
		} else if (RT.bool(input.get(FIELD_PARENTS))) {
			Files.createDirectories(target);
		} else {
			Files.createDirectory(target);
		}
		return Maps.of("created", CVMBool.create(!existed), "path", target.toString());
	}

	static ACell delete(Path target, Path protectedRoot, AMap<AString, ACell> input)
			throws IOException {
		if (!Files.exists(target)) return Maps.of("deleted", CVMBool.FALSE, "existed", CVMBool.FALSE);
		if (protectedRoot != null && target.equals(protectedRoot)) {
			throw new InvalidInputException("Refusing to delete the root itself");
		}
		if (Files.isDirectory(target) && RT.bool(input.get(FIELD_RECURSIVE))) {
			deleteRecursive(target);
		} else {
			Files.delete(target);
		}
		return Maps.of("deleted", CVMBool.TRUE, "existed", CVMBool.TRUE);
	}

	/** One version of a file, or null if missing or a directory. */
	private static ABlob fileData(DLPath path) throws IOException {
		var entry = path.getFileSystem().entry(path);
		return entry == null ? null : entry.data();
	}

	/** Size, bytes and later streams all refer to the captured version. */
	static BlobContent dlfsContent(DLPath path, AString ref) throws IOException {
		ABlob data = fileData(path);
		if (data == null) throw new NotFoundException(NO_DLFS_FILE + ref, ref.toString());
		return BlobContent.of(data);
	}

	/** One atomic edit of the authorised entry, without resolving its display name again. */
	static ACell setMetadata(Path target, ACell metadata) throws IOException {
		if (!(target instanceof DLPath file)) throw new UnsupportedException(DLFSAdapter.NO_METADATA);
		file.getFileSystem().setMetadata(file, metadata);
		return Maps.of(Fields.METADATA, metadata);
	}

	static ACell stat(Path target, Boolean readOnly) throws IOException {
		BasicFileAttributes attrs;
		ACell metadata = null;
		if (target instanceof DLPath file) {
			// Size, times and metadata must describe the same file version.
			var entry = file.getFileSystem().entry(file);
			if (entry == null) return Maps.of("exists", CVMBool.FALSE);
			attrs = DLFSFileAttributes.fromEntry(entry);
			metadata = entry.metadata();
		} else {
			if (!Files.exists(target)) return Maps.of("exists", CVMBool.FALSE);
			attrs = Files.readAttributes(target, BasicFileAttributes.class);
		}
		String type = attrs.isDirectory() ? "directory"
			: attrs.isRegularFile() ? "file"
			: attrs.isSymbolicLink() ? "symlink" : "other";
		AMap<AString, ACell> out = Maps.of(
			"exists", CVMBool.TRUE,
			"type", type,
			"size", CVMLong.create(attrs.size()),
			"modified", CVMLong.create(attrs.lastModifiedTime().toMillis())
		);
		if (metadata != null) out = out.assoc(Fields.METADATA, metadata);
		if (readOnly != null) out = out.assoc(Strings.create("readOnly"), CVMBool.create(readOnly));
		if (attrs.isRegularFile()) {
			out = out.assoc(Strings.create("mime"),
				Strings.create(MimeUtils.guessByName(displayName(target))));
		}
		return out;
	}

	private static void deleteRecursive(Path dir) throws IOException {
		List<Path> children = new ArrayList<>();
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path child : stream) children.add(child);
		}
		for (Path child : children) {
			if (Files.isDirectory(child) && !Files.isSymbolicLink(child)) deleteRecursive(child);
			else Files.delete(child);
		}
		Files.delete(dir);
	}

	private static int boundedInt(AMap<AString, ACell> input, String key,
			int defaultValue, int min, int max) {
		ACell value = input.get(Strings.create(key));
		if (!(value instanceof CVMLong number)) return defaultValue;
		return (int) Math.max(min, Math.min(max, number.longValue()));
	}

	private static String humanSize(long bytes) {
		if (bytes < 1024) return bytes + " B";
		if (bytes < 1024L * 1024) return String.format("%.1f KB", bytes / 1024.0);
		if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
		return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
	}

	private static boolean looksLikeText(byte[] bytes) {
		if (bytes.length == 0) return true;
		String value = new String(bytes, StandardCharsets.UTF_8);
		if (value.getBytes(StandardCharsets.UTF_8).length != bytes.length) return false;
		int suspicious = 0;
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == 0) return false;
			if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') suspicious++;
		}
		return suspicious * 32 < bytes.length;
	}

	private static boolean exists(Path path) {
		FileSystem fs = path.getFileSystem();
		return fs == java.nio.file.FileSystems.getDefault()
			? Files.exists(path, LinkOption.NOFOLLOW_LINKS) : Files.exists(path);
	}
}
