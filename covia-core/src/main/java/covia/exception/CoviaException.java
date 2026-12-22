package covia.exception;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;

/**
 * Base class for Covia client and server custom exceptions. Its message is
 * written for the caller. A failure the caller can cause or act on is one of
 * its subtypes; a {@link FaultException} is a scope's report of a fault in
 * code the request ran. Anything else reaching a caller has not been reported
 * yet: the scope it escapes reports it ({@link FaultException#within}).
 */
@SuppressWarnings("serial")
public class CoviaException extends RuntimeException {

	private String code;
	private transient AMap<AString, ACell> info;

	public CoviaException(String message) {
		super(message);
	}

	public CoviaException(String message, Throwable cause) {
		super(message, cause);
	}

	/**
	 * The {@code errorCode} a Job failed with this exception records, or null
	 * for none: the code its type defines, or the one whoever raised it
	 * {@linkplain #recording gave it}. A {@link JobFailedException} has none,
	 * since its code is its own Job's.
	 */
	public String failureCode() {
		return code;
	}

	/** The {@code info} a Job failed with this exception records, or null for none. */
	public AMap<AString, ACell> failureInfo() {
		return info;
	}

	/**
	 * Gives this failure the {@code errorCode} and {@code info} a Job failed
	 * with it records, for a kind of failure that several exception types
	 * report. Called as the failure is raised, before anyone else sees it.
	 *
	 * @param code the producer's code, or null for none
	 * @param info the structured facts that go with it, or null for none
	 * @return this failure
	 */
	public CoviaException recording(String code, AMap<AString, ACell> info) {
		this.code = code;
		this.info = info;
		return this;
	}

	/**
	 * The reason a failure gives its caller, looking through async wrappers:
	 * a CoviaException's message. Null for anything else, including a
	 * CoviaException without a message, whose text is not written for the
	 * caller and may carry a remote's body or a credential.
	 */
	public static String reasonOf(Throwable t) {
		Throwable cause = unwrap(t);
		if (!(cause instanceof CoviaException)) return null;
		String message = cause.getMessage();
		return (message == null || message.isBlank()) ? null : message;
	}

	/**
	 * Whether a failure is the venue's own, which every surface answers as a
	 * server failure: a fault some scope has reported, or the venue's own data
	 * failing its integrity check. Looks through async wrappers.
	 */
	public static boolean isVenueFailure(Throwable t) {
		Throwable cause = unwrap(t);
		return (cause instanceof FaultException) || (cause instanceof IntegrityException);
	}

	/** Looks through {@code CompletionException} and {@code ExecutionException} wrappers to the failure itself. */
	static Throwable unwrap(Throwable t) {
		Throwable cause = t;
		while ((cause instanceof java.util.concurrent.CompletionException
				|| cause instanceof java.util.concurrent.ExecutionException)
				&& cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		return cause;
	}

}
