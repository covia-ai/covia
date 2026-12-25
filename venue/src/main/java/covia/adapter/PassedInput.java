package covia.adapter;

import convex.core.data.AString;
import covia.venue.RequestContext;

/**
 * What an operation passes on when it runs another operation its caller names:
 * the part of its input that is the other's, and whether it returns the
 * other's output as its own. Its adapter says so ({@link AAdapter#passesOn}),
 * so a job record hides in it what the other operation declares secret
 * ({@code operation.secretFields}).
 *
 * @param field The input field holding the other operation's input, or null
 *        when the whole input is the other's
 * @param operation The other operation's reference, or null when it is not
 *        known here, as one that another venue runs. All that is passed on is
 *        then hidden, as it is when the reference does not resolve
 * @param ctx The context the reference is resolved in
 * @param output True when the output is the other operation's output
 */
public record PassedInput(AString field, AString operation, RequestContext ctx, boolean output) {

	/** Input at {@code field} passed to an operation that is not known here. */
	public static PassedInput unknown(AString field) {
		return new PassedInput(field, null, null, false);
	}
}
