package covia.venue;

import java.io.IOException;

import covia.exception.ConflictException;
import covia.exception.InvalidStateException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;

/**
 * Host seam for store maintenance (covia#452). The host —
 * {@link covia.venue.server.VenueServer} — owns the store; the Engine only
 * relays requests from venue-owned operations, exactly as {@link VenueProcess}
 * does for process restart. Embedders that adopt a caller-opened store may
 * install their own implementation.
 *
 * <p>Online collection drives Convex's own cycle ({@code startGC → transferGC
 * → verifyGC → completeGC}; {@code convex-core/docs/ETCH_GC.md}) while the
 * venue keeps serving: writes redirect to the target file from the start of
 * the cycle and reads fall back to the old file. After cutover the old
 * {@code EtchStore} handle stays a fully functional view — reads across both
 * files, writes routed to the successor's file — so the venue keeps using it
 * and no in-memory reference has to be rebound; the successor is retained only
 * to be cleanly closed at shutdown. The superseded file is deleted when the old
 * handle closes and the collected file is adopted under the store's name on the
 * next start.</p>
 */
public interface StoreControl {
	String BACKUP_UNSUPPORTED = "Store checkpoints are unavailable on this host";
	/** Refusal of a backup path where a file already is: a checkpoint never replaces one. */
	String BACKUP_EXISTS = "Backup file already exists: %s";

	/** Where the store's collection stands. */
	record Status(String file, long bytes, boolean inProgress, boolean sweepComplete,
			boolean completed, String collectedFile, long collectedBytes) {}

	/** Outcome of a completed online cycle. */
	record Result(long bytesBefore, long bytesAfter, long elapsedMillis, String file,
			String collectedFile, String backupFile) {
		public Result(long bytesBefore, long bytesAfter, long elapsedMillis, String file, String collectedFile) {
			this(bytesBefore, bytesAfter, elapsedMillis, file, collectedFile, null);
		}
	}

	/**
	 * Reports the store's collection state.
	 *
	 * @throws UnsupportedException when the store is not a persistent file
	 */
	Status status() throws IOException;

	/**
	 * Runs one full online cycle on the calling thread and cuts over.
	 *
	 * @throws UnsupportedException when the store is not a persistent file
	 * @throws InvalidStateException when a cycle already completed in this
	 *         process (restart to collect again)
	 * @throws UnavailableException when a cycle is already running, or free disk
	 *         is short of the current file size
	 * @throws IOException on a storage failure; the cycle is cancelled and the
	 *         original file remains authoritative
	 */
	Result collect() throws IOException;

	/** Retains the pre-cycle store at a new path on the same filesystem.
	 * The checkpoint is ready to open/copy only after the original store closes.
	 * Existing embedded hosts must opt in explicitly. A host refuses a path
	 * where a file already is with {@link ConflictException} ({@link #BACKUP_EXISTS}). */
	default Result collect(String backupFile) throws IOException {
		if (backupFile != null) throw new UnsupportedException(BACKUP_UNSUPPORTED);
		return collect();
	}

	/** Null retention inherits host policy; false opts out; true chooses a fresh backup path. */
	default Result collect(String backupFile, Boolean retainSuperseded) throws IOException {
		if (Boolean.TRUE.equals(retainSuperseded)) throw new UnsupportedException(BACKUP_UNSUPPORTED);
		return collect(backupFile);
	}

	/**
	 * Whether the open store is encrypted, whatever the configuration asks for:
	 * a store file keeps the encryption it was created with.
	 */
	default boolean isEncrypted() {
		return false;
	}

	/** Cancels a running cycle, rolling the store back to its original file; a no-op when none is running. */
	void cancel() throws IOException;
}
