package covia.venue;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.lang.RT;
import covia.exception.InvalidInputException;

/**
 * How credentials are told apart by name and form: the names of headers and
 * settings that hold one, and references to stored credentials, which are no
 * secret themselves.
 */
public final class Credentials {

	/** The headers HTTP itself carries a request's credentials in, in lower case. */
	public static final Set<String> HEADERS = Set.of("authorization", "proxy-authorization", "cookie");

	/** Broad on purpose: a name in doubt is taken to hold a credential. */
	private static final Pattern NAMED = Pattern.compile(
		"auth|cookie|key|token|secret|passw|phrase|credential|session|signature|bearer|jwt|seed|mnemonic");

	/**
	 * {@code s/NAME}, {@code <did>/s/NAME} or {@code u:<user>/s/NAME}; a connected
	 * account, {@code oauth/<provider>}; and a held phrase, by {@code did:key} or
	 * path. Its other IDs look as a literal seed might, so they don't count.
	 */
	private static final Pattern REFERENCE = Pattern.compile(
		"(?:/|(?:did|u):[^/\\s]+/)?s/[A-Za-z0-9_.-]+|oauth/[A-Za-z0-9_-]+"
		+ "|did:key:z[A-Za-z0-9]+|(?:did|u):[^/\\s]+/x/crypto/mnemonics/[A-Za-z0-9:]+");

	/** Refuses a credential that can't be a header's value; takes what {@link #shown} says of it. */
	public static final String NOT_SENDABLE = "The credential %s cannot be sent: it holds a line break or another character no HTTP header can. Store it again without it";

	/** Refuses a credential field that isn't text; takes the field's name. */
	public static final String NOT_TEXT = "%s must be text";

	/** Stands in a message for what was given where a reference belongs. */
	static final String NOT_SHOWN = "(not shown: it is not an s/<name> reference)";

	private Credentials() { }

	/** Whether a header or setting of this name may hold a credential, whatever its case. */
	public static boolean isNamed(String name) {
		return NAMED.matcher(name.toLowerCase(Locale.ROOT)).find();
	}

	/** Whether {@code value} has the form of a reference to a stored credential, whether or not it names one. */
	public static boolean isReference(String value) {
		return REFERENCE.matcher(value).matches();
	}

	/**
	 * The credential, or the reference to one, in a field of an operation's input.
	 *
	 * @return the text, or null when the field is absent
	 * @throws InvalidInputException naming the field when it holds anything but text, so
	 *         that no request is sent without the credential its caller meant to give
	 */
	public static AString input(ACell input, AString field) {
		ACell value = RT.getIn(input, field);
		if (value == null) return null;
		if (!(value instanceof AString text)) throw new InvalidInputException(NOT_TEXT.formatted(field));
		return text;
	}

	/** Whether an HTTP header can have this value: Latin-1 text without control characters but tabs. */
	public static boolean isHeaderValue(String value) {
		return value.chars().allMatch(c -> c == '\t' || (c >= ' ' && c != 0x7F && c <= 0xFF));
	}

	/**
	 * {@code value}, about to be sent in a header. HTTP clients refuse one that no
	 * header can have in words that repeat it, so it is refused here first.
	 *
	 * @param value the credential, or null for none
	 * @param reference what it was read from, or null when it was given itself
	 * @throws InvalidInputException naming the reference, never the value
	 */
	public static String sendable(String value, String reference) {
		if (value != null && !isHeaderValue(value)) throw new InvalidInputException(NOT_SENDABLE.formatted(shown(reference)));
		return value;
	}

	/** {@code reference} as a message may show it. Anything but a reference may be the secret itself, given by mistake. */
	public static String shown(String reference) {
		return (reference != null && isReference(reference)) ? "'" + reference + "'" : NOT_SHOWN;
	}
}
