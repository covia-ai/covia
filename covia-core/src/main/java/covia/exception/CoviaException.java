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

	public CoviaException(String message) {
		super(message);
	}

	public CoviaException(String message, Throwable cause) {
		super(message, cause);
	}

	/**
	 * The {@code errorCode} a Job failed with this exception records, or null
	 * for none. Only an exception type with a code of its own defines one: a
	 * {@link JobFailedException} does not, since its code is its own Job's.
	 */
	public String failureCode() {
		return null;
	}

	/** The {@code errorDetails} that go with {@link #failureCode}, or null for none. */
	public AMap<AString, ACell> failureDetails() {
		return null;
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
