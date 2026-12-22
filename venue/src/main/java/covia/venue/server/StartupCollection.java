package covia.venue.server;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.Hash;
import convex.core.data.Ref;
import convex.etch.EtchConfig;
import convex.etch.EtchStore;
import convex.etch.EtchVerifier;

/**
 * Garbage-collects a persistent store at start-up, before anything holds a
 * reference into it (covia#451), so that a crash at any point leaves a store
 * the next start opens (covia#614).
 *
 * <p>Convex exports what the root still reaches into a new, cleanly closed
 * file ({@link EtchStore#exportCheckpoint}). The store's own file is only read
 * until that copy is complete and checked; then one atomic rename puts the
 * copy in its place. Until the rename the next start opens the store as it
 * was, and after it the collected store.</p>
 *
 * <p>Everything on the way lives in {@code <store>.collecting/}, which only a
 * process holding the store's lock touches, so whatever a crash left there is
 * cleared at the next start ({@link #clearInterrupted}).</p>
 */
final class StartupCollection {

	private static final Logger log = LoggerFactory.getLogger(StartupCollection.class);

	/** What the working directory's name adds to the store's. */
	static final String DIRECTORY = ".collecting";

	/** The complete copy, in the working directory. */
	static final String COLLECTED = "collected.etch";

	/** A second name for the store's old file while it is replaced, in the working directory. */
	static final String SUPERSEDED = "superseded.etch";

	private static final int REPLACE_ATTEMPTS = 10;
	private static final long REPLACE_RETRY_MILLIS = 100;

	/** The points between which the files on disk change. */
	enum Step {
		/** The collected copy is complete and checked. */
		COPIED,
		/** The store is closed; nothing is replaced yet. */
		CLOSED,
		/** The old file has its second name, where it is to be kept. */
		LINKED,
		/** The collected copy is the store. */
		REPLACED
	}

	private final EtchStore store;
	private final Path file;
	private final EtchConfig etchConfig;
	private final boolean retainSuperseded;
	private final Consumer<Step> reached;

	/** @param reached told each step as it is done, for tests that stop there */
	StartupCollection(EtchStore store, File file, EtchConfig etchConfig, boolean retainSuperseded,
			Consumer<Step> reached) throws IOException {
		this.store = store;
		this.file = file.getCanonicalFile().toPath();
		this.etchConfig = etchConfig;
		this.retainSuperseded = retainSuperseded;
		this.reached = reached;
	}

	/** See {@link VenueServer#collectAtStartup(EtchStore, File, EtchConfig, boolean)}. */
	EtchStore run() throws IOException {
		Ref<ACell> root = store.getRootRef();
		if (root == null || root.getValue() == null) {
			log.info("Etch GC at startup skipped: {} has no root data yet", file);
			return store;
		}
		if (!store.getFile().getCanonicalFile().toPath().equals(file)) {
			// An online collection's file, opened directly because its rename to
			// the store's name is still to come: Convex's recovery does that first.
			log.info("Etch GC at startup skipped: {} is already collected and takes the store's name"
				+ " at a later start", store.getFile());
			return store;
		}
		long started = System.currentTimeMillis();
		long before = store.getEtch().getDataLength();
		Path collected;
		try {
			clearInterrupted(file);
			collected = copy(root.getHash());
		} catch (IOException | RuntimeException e) {
			log.error("Etch GC at startup failed for {}; continuing on the uncollected store", file, e);
			clearQuietly();
			return store;
		}
		reached.accept(Step.COPIED);
		store.close();
		reached.accept(Step.CLOSED);
		try {
			if (retainSuperseded) {
				Files.createLink(workingDirectory(file).resolve(SUPERSEDED), file);
				reached.accept(Step.LINKED);
			}
			replace(collected, file);
		} catch (IOException | RuntimeException e) {
			log.error("Etch GC at startup could not replace {}; continuing on the uncollected store", file, e);
			clearQuietly();
			return open(file.toFile(), etchConfig);
		}
		reached.accept(Step.REPLACED);
		clearQuietly();
		EtchStore reopened = open(file.toFile(), etchConfig);
		long after = reopened.getEtch().getDataLength();
		long reclaimed = Math.max(0, before - after);
		log.info("Etch GC at startup: {} -> {} bytes ({}% reclaimed) in {} ms; store file {}",
			before, after, (before > 0) ? (100 * reclaimed / before) : 0,
			System.currentTimeMillis() - started, reopened.getFile());
		return reopened;
	}

	/** Copies what the root reaches into a closed file, checked to hold all of it. */
	private Path copy(Hash root) throws IOException {
		Path directory = Files.createDirectory(workingDirectory(file));
		File copy = store.exportCheckpoint(root, directory.resolve(COLLECTED).toFile());
		try (EtchStore check = open(copy, etchConfig)) {
			if (!root.equals(check.getRootHash())) throw new IOException("The collected file has another root");
			List<Hash> missing = EtchVerifier.findMissing(check.getEtch(), root);
			if (!missing.isEmpty()) {
				throw new IOException(missing.size()
					+ " value(s) reachable from the root are missing from the collected file");
			}
		}
		// Convex makes the copy readable by its owner alone: keep the access
		// the operator gave the store.
		PosixFileAttributeView access = Files.getFileAttributeView(copy.toPath(), PosixFileAttributeView.class);
		if (access != null) access.setPermissions(Files.getPosixFilePermissions(file));
		return copy.toPath();
	}

	private void clearQuietly() {
		try {
			clearInterrupted(file);
		} catch (IOException | RuntimeException e) {
			log.warn("Could not clear {}; the next start tries again", workingDirectory(file), e);
		}
	}

	/**
	 * Clears what a start-up collection of this store left in its working
	 * directory. An old file that has been replaced was to be kept, so it gets
	 * its checkpoint name; everything else there is a copy, or a second name for
	 * the store's own file. The caller holds the store open, or is between
	 * closing it and opening it again.
	 */
	static void clearInterrupted(File store) throws IOException {
		clearInterrupted(store.getCanonicalFile().toPath());
	}

	private static void clearInterrupted(Path file) throws IOException {
		Path directory = workingDirectory(file);
		if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
		Path superseded = directory.resolve(SUPERSEDED);
		if (Files.exists(superseded) && !Files.isSameFile(superseded, file)) {
			Path checkpoint = checkpointFile(file.toFile()).toPath();
			Files.move(superseded, checkpoint);
			log.info("Etch GC startup checkpoint ready: {}; retained until operator removal", checkpoint);
		}
		try (DirectoryStream<Path> left = Files.newDirectoryStream(directory)) {
			for (Path path : left) Files.delete(path);
		}
		Files.delete(directory);
	}

	/**
	 * Renames {@code from} to {@code to} in one step. Where the store is mapped
	 * as byte buffers, Windows refuses until they are garbage-collected, hence
	 * the retries.
	 */
	private static void replace(Path from, Path to) throws IOException {
		for (int attempt = 1;; attempt++) {
			try {
				Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
				break;
			} catch (AtomicMoveNotSupportedException | NoSuchFileException e) {
				throw e;
			} catch (IOException e) {
				if (attempt >= REPLACE_ATTEMPTS) throw e;
				System.gc();
				try {
					Thread.sleep(REPLACE_RETRY_MILLIS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					InterruptedIOException stopped = new InterruptedIOException("Interrupted while replacing " + to);
					stopped.addSuppressed(e);
					throw stopped;
				}
			}
		}
		// Without this a power cut could bring the old file back after the venue
		// has written to the new one. Windows cannot open a directory.
		try (FileChannel directory = FileChannel.open(to.getParent(), StandardOpenOption.READ)) {
			directory.force(true);
		} catch (IOException e) {
			log.debug("Could not force {} to disk", to.getParent(), e);
		}
	}

	private static Path workingDirectory(Path file) {
		return file.resolveSibling(file.getFileName() + DIRECTORY);
	}

	/** A new name beside the store, outside Convex's GC recovery naming scheme. */
	static File checkpointFile(File store) {
		return new File(store.getAbsoluteFile().getParentFile(), store.getName()
			+ ".checkpoint-" + System.currentTimeMillis() + "-" + UUID.randomUUID() + ".etch");
	}

	private static EtchStore open(File file, EtchConfig etchConfig) throws IOException {
		return (etchConfig != null) ? EtchStore.create(file, etchConfig) : EtchStore.create(file);
	}
}
