package covia.adapter;

import java.io.IOException;

import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.venue.Credentials;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Resolves the credentials a caller names for an outbound request: a stored
 * secret, {@code s/NAME}, or a connected account's token,
 * {@code oauth/<provider>}. Each use is checked against the caller's authority
 * for the request's destination.
 */
public final class OutboundCredentials {

	private OutboundCredentials() {}

	/** The secret {@code reference} names; {@code field} is the input it came from, for a refusal. */
	public static String secret(Engine engine, RequestContext ctx, String reference, String field, String destination) {
		String resolved = engine.resolveSecret(reference, ctx, destination);
		if (resolved == null) {
			throw new NotFoundException("Cannot resolve " + field + " reference "
				+ Credentials.shown(reference) + "; store it with secret:set or pass an existing s/<name> reference", reference);
		}
		return resolved;
	}

	/** As {@link #secret}, for a header's value. */
	public static String header(Engine engine, RequestContext ctx, String reference, String field, String destination) {
		return Credentials.sendable(secret(engine, ctx, reference, field, destination), reference);
	}

	/** The {@code Authorization} value for a {@code bearerSecret}: a secret, or a fresh token of the caller's connected account. */
	public static String bearer(Engine engine, RequestContext ctx, String reference, String destination) {
		return "Bearer " + (reference.startsWith(TokenSource.PREFIX)
			? connectionToken(engine, ctx, reference.substring(TokenSource.PREFIX.length()), destination)
			: header(engine, ctx, reference, "bearerSecret", destination));
	}

	private static String connectionToken(Engine engine, RequestContext ctx, String provider, String destination) {
		TokenSource source = engine.findAdapter(TokenSource.class);
		if (source == null) {
			throw new UnsupportedException("bearerSecret \"oauth/" + provider
				+ "\" needs the oauth adapter, which is not registered on this venue");
		}
		try {
			return source.accessToken(ctx, provider, destination);
		} catch (IOException e) {
			throw new UnavailableException("Could not obtain an access token for " + provider + ": " + e.getMessage(), e);
		}
	}
}
