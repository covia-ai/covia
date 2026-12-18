package covia.exception;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.api.Fields;

/**
 * A model provider declined to answer a call, as a refusal or a content
 * filter. Its message never carries the provider's free text. A Job failed
 * with it records {@link #CODE} and who declined, for which model and in what
 * category, so a caller can tell a decline from any other failure without
 * reading the message (MODELS.md §5.3).
 */
@SuppressWarnings("serial")
public class ModelDeclinedException extends ResponseException {

	/** The {@code errorCode} of a Job that failed because a model provider declined. */
	public static final String CODE = "model:declined";

	private final transient AMap<AString, ACell> details;

	/**
	 * @param provider the provider that declined
	 * @param model the model asked
	 * @param category the provider's own name for the kind of decline, or null when it gives none
	 */
	public ModelDeclinedException(String message, String provider, String model, String category) {
		this(message, details(provider, model, category), null);
	}

	private ModelDeclinedException(String message, AMap<AString, ACell> details, Throwable cause) {
		super(message);
		this.details = details;
		if (cause != null) initCause(cause);
	}

	private static AMap<AString, ACell> details(String provider, String model, String category) {
		AMap<AString, ACell> details = Maps.empty();
		if (provider != null) details = details.assoc(Fields.PROVIDER, Strings.create(provider));
		if (model != null) details = details.assoc(Fields.MODEL, Strings.create(model));
		if (category != null) details = details.assoc(Fields.CATEGORY, Strings.create(category));
		return details;
	}

	@Override
	public String failureCode() {
		return CODE;
	}

	/** {@code {provider, model, category}}, each present when known. */
	@Override
	public AMap<AString, ACell> failureDetails() {
		return details;
	}

	/**
	 * The decline a failure reports, or null when it reports none: one raised
	 * in this venue, or one a failed Job recorded, as an operation that ran on
	 * another venue gives. One that an operation reported in words of its own,
	 * with the decline as its cause, keeps those words. A fault is never a
	 * decline, whatever caused it.
	 */
	public static ModelDeclinedException find(Throwable failure) {
		Throwable reported = unwrap(failure);
		for (Throwable t = reported; t != null; t = t.getCause()) {
			if (FaultException.isFault(t)) return null;
			AMap<AString, ACell> details = null;
			if (t instanceof ModelDeclinedException declined) {
				if (t == reported) return declined;
				details = declined.details;
			} else if (t instanceof JobFailedException failed && CODE.equals(failed.getErrorCode())) {
				AMap<AString, ACell> recorded = failed.getErrorDetails();
				details = text(recorded, Fields.PROVIDER, text(recorded, Fields.MODEL, text(recorded, Fields.CATEGORY, Maps.empty())));
			}
			if (details == null) continue;
			String reason = reasonOf(reported);
			return new ModelDeclinedException((reason != null) ? reason : t.getMessage(), details, reported);
		}
		return null;
	}

	/** {@code details} with {@code recorded}'s {@code key}, when it is a string. */
	private static AMap<AString, ACell> text(AMap<AString, ACell> recorded, AString key, AMap<AString, ACell> details) {
		AString value = RT.ensureString(RT.getIn(recorded, key));
		return (value == null) ? details : details.assoc(key, value);
	}
}
