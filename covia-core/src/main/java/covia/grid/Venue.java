package covia.grid;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import convex.auth.did.DID;
import convex.auth.did.DIDURL;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Strings;

public abstract class Venue {

	private AString user;
	private AString jobOwner;

	/** Lookup namespace for Job requests, not an identity or authority override. */
	public void setJobOwner(AString owner) { this.jobOwner = owner; }
	public AString getJobOwner() { return jobOwner; }

	/**
	 * Set the user identity (DID) for this venue client.
	 * All operations will be associated with this identity.
	 * @param did User DID, or null for anonymous
	 */
	public void setUser(AString did) {
		this.user = did;
	}

	/**
	 * Set the user identity (DID) for this venue client.
	 * @param did User DID string, or null for anonymous
	 */
	public void setUser(String did) {
		this.user = (did != null) ? Strings.create(did) : null;
	}

	/**
	 * Sets the raw UCAN envelope (JWT strings) to present with requests. Normally
	 * this contains capability grants. A relay request may additionally carry a
	 * target-audienced empty-att credential; it remains inert until an explicit
	 * remote-authentication instruction installs it as the target's bearer. Base
	 * implementation is a no-op; transports with a UCAN channel override.
	 * @param jwts grant tokens and optional inert relay credentials, or null/empty
	 */
	public void setUcans(java.util.List<String> jwts) {
		// no-op by default
	}

	/**
	 * Get the current user identity (DID) for this venue client.
	 * @return User DID, or null if anonymous
	 */
	public AString getUser() {
		return user;
	}

	/**
	 * Resolves an asset reference at the connected Venue. This string overload
	 * accepts the complete reference vocabulary; use {@link #getAsset(Hash)}
	 * only when caller-relative hash semantics are specifically intended.
	 * @param assetRef asset reference (hash, lattice path, or DID URL)
	 * @return Asset instance
	 * @throws IOException
	 */
	public Asset getAsset(String assetRef) throws IOException {
		return resolveAsset(assetRef);
	}

	/**
	 * Gets an  asset from the connected Venue
	 * @param assetID The asset ID
	 * @return Asset instance, or null if does not exist at the target venue
	 * @throws IOException If fetching the asset metadata failed
	 */
	public abstract Asset getAsset(Hash assetID) throws IOException;

	/**
	 * Get the DID for this Venue, or null if the Venue has no public DID
	 */
	public abstract DID getDID();

	/**
	 * Submits an operation on the connected venue, returning a Job.
	 * The returned future completes when the job is submitted (typically PENDING),
	 * not when the job finishes. Use {@code job.future()} or {@code job.awaitResult()}
	 * to wait for the job to complete.
	 *
	 * @param assetID The AssetID of the operation to invoke
	 * @param input The input parameters for the operation as an ACell
	 * @return Future for the submitted Job (likely PENDING)
	 */
	public abstract CompletableFuture<Job> invoke(Hash assetID, ACell input);

	/**
	 * Submits an operation specified by a string alias or asset ID.
	 * The returned future completes when the job is submitted (typically PENDING),
	 * not when the job finishes. Use {@code job.future()} or {@code job.awaitResult()}
	 * to wait for the job to complete.
	 * <p>
	 * Default implementation accepts hexadecimal asset IDs.
	 * Concrete subclasses should override if they support aliases.
	 *
	 * @param operation Operation identifier (alias or asset ID)
	 * @param input Operation input
	 * @return Future for the submitted Job (likely PENDING)
	 */
	public CompletableFuture<Job> invoke(String operation, ACell input) {
		Hash assetID = Hash.parse(operation);
		if (assetID == null) {
			throw new IllegalArgumentException("Operation must be an asset hash for this venue implementation: " + operation);
		}
		return invoke(assetID, input);
	}

	/**
	 * Runs an operation and returns its result without exposing a Job handle.
	 * Implementations still execute through the venue's Job lifecycle; operation
	 * metadata and venue policy decide whether that internal Job is durable.
	 *
	 * @param assetID operation asset ID
	 * @param input operation input
	 * @return future completing with the operation output
	 */
	public CompletableFuture<ACell> run(Hash assetID, ACell input) {
		return invoke(assetID, input).thenCompose(Job::future);
	}

	/**
	 * Runs an operation identified by an alias or asset ID and returns its result.
	 * This is result-oriented, not synchronous: callers may compose or await the
	 * returned future. Use {@link #invoke(String, ACell)} when a durable Job handle
	 * is part of the desired API contract.
	 */
	public CompletableFuture<ACell> run(String operation, ACell input) {
		Hash assetID = Hash.parse(operation);
		if (assetID == null) {
			throw new IllegalArgumentException("Operation must be an asset hash for this venue implementation: " + operation);
		}
		return run(assetID, input);
	}

	/**
	 * Runs an operation with a transient Job wrapper and returns only its result.
	 * There is no durable Job ID to poll or recover, so callers must await the
	 * returned future through completion. Implementations may require an explicit
	 * venue opt-in and must fail rather than silently create a durable Job.
	 */
	public CompletableFuture<ACell> runPrivate(Hash assetID, ACell input) {
		return CompletableFuture.failedFuture(new UnsupportedOperationException(
			"Private result-oriented runs are not supported by this venue implementation"));
	}

	/** Private result-oriented run identified by an alias or asset ID. */
	public CompletableFuture<ACell> runPrivate(String operation, ACell input) {
		Hash assetID = Hash.parse(operation);
		if (assetID == null) {
			throw new IllegalArgumentException(
				"Operation must be an asset hash for this venue implementation: " + operation);
		}
		return runPrivate(assetID, input);
	}

	public CompletableFuture<Job> getJob(String jobId) {
		return getJob(Job.parseID(jobId));
	}

	public abstract CompletableFuture<Job> getJob(Blob jobId);

	public CompletableFuture<AMap<AString, ACell>> getJobStatus(String jobId) {
		return getJobStatus(Job.parseID(jobId));
	}

	public abstract CompletableFuture<AMap<AString, ACell>> getJobStatus(Blob jobId);

	public CompletableFuture<ACell> awaitJobResult(String jobId) {
		return awaitJobResult(Job.parseID(jobId));
	}

	public abstract CompletableFuture<ACell> awaitJobResult(Blob jobId);

	public DIDURL getAssetDID(Hash id) {
		return DIDURL.create(getDID()).withPath("/a/"+id.toHexString());
	}

	protected abstract AContent getAssetContent(Hash id) throws IOException;

	/**
	 * Gets asset content through the same general reference vocabulary as
	 * {@link #resolveAsset(String)}. Implementations with a general resolver
	 * override this; the default retains hash-only compatibility.
	 */
	protected AContent getAssetContent(String ref) throws IOException {
		return getAssetContent(Assets.parseAssetID(ref));
	}

	// ------------------------------------------------------------------
	// Asset resolution and registration
	// ------------------------------------------------------------------

	/**
	 * Resolves an asset reference to an Asset. Default implementation handles
	 * hex hash and DID URL formats. Subclasses may add additional resolution
	 * (e.g. operation names).
	 *
	 * @param ref Asset reference string (hex hash, DID URL, or implementation-specific)
	 * @return Resolved Asset, or null if not found
	 */
	public Asset resolveAsset(String ref) throws IOException {
		try {
			Hash h = Assets.parseAssetID(ref);
			return getAsset(h);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	/**
	 * Resolves a named catalog operation to its asset id at this venue.
	 *
	 * <p>A name is a mutable binding maintained by the venue — the returned
	 * id is what the name resolves to NOW, on the venue's word. (Contrast
	 * with a hash reference, which is self-verifying.) Venues that publish
	 * a named catalog override this; the default knows no names.</p>
	 *
	 * @param name Catalog operation name, e.g. "v/ops/json/merge"
	 * @return The asset id the name currently binds to, or null if unknown
	 */
	public Hash getOperationId(String name) throws IOException {
		return null;
	}

	/**
	 * Register a new asset at this venue.
	 * @param metadata JSON metadata string
	 * @return The asset ID (SHA256 hash of metadata)
	 */
	public abstract Hash registerAsset(AString metadata) throws IOException;

	/**
	 * Get the total number of assets at this venue.
	 * @return Asset count
	 */
	public abstract long getAssetCount();

	/**
	 * List asset IDs with pagination.
	 * @param offset Starting offset (0-based)
	 * @param limit Maximum number of IDs to return
	 * @return List of asset Hash IDs
	 */
	public abstract List<Hash> listAssetIDs(long offset, long limit);

	// ------------------------------------------------------------------
	// Content operations
	// ------------------------------------------------------------------

	/**
	 * Upload content for an asset. The content hash must match the SHA256
	 * specified in the asset's metadata.
	 *
	 * @param asset Asset to upload content for
	 * @param content Content data as an input stream
	 * @return Hash of the stored content
	 */
	public abstract Hash putAssetContent(Asset asset, InputStream content) throws IOException;

	// ------------------------------------------------------------------
	// Job management
	// ------------------------------------------------------------------

	/**
	 * Cancel a running job.
	 * @param jobId Job identifier
	 * @return Acceptance acknowledgement, or null if job not found
	 */
	public abstract AMap<AString, ACell> cancelJob(Blob jobId);

	/**
	 * Pause a running job.
	 * @param jobId Job identifier
	 * @return Acceptance acknowledgement, or null if job not found
	 */
	public abstract AMap<AString, ACell> pauseJob(Blob jobId);

	/**
	 * Resume a paused job.
	 * @param jobId Job identifier
	 * @return Acceptance acknowledgement, or null if job not found
	 */
	public abstract AMap<AString, ACell> resumeJob(Blob jobId);

	/**
	 * Delete a job record. A job that has not finished is cancelled first,
	 * so its work stops.
	 * @param jobId Job identifier
	 * @return true if the job was deleted, false if not found
	 */
	public abstract boolean deleteJob(Blob jobId);

	/**
	 * List all job IDs at this venue.
	 * @return List of job ID Blobs
	 */
	public abstract List<Blob> listJobs();

	/**
	 * Sends a message to a running job's message queue.
	 * Default implementation throws UnsupportedOperationException.
	 * Subclasses should override to provide message delivery.
	 *
	 * @param jobId Job ID
	 * @param message Message content as a map
	 */
	public void sendMessage(String jobId, AMap<AString, ACell> message) {
		throw new UnsupportedOperationException("sendMessage not supported by this venue type");
	}
}
