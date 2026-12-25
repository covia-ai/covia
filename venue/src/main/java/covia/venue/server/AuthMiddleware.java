package covia.venue.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.Semaphore;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.A2AAdapter;
import covia.adapter.MCPAdapter;
import covia.adapter.token.AccessToken;
import covia.adapter.token.AccessTokens;
import covia.adapter.token.TokenAdapter;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.venue.Audit;
import covia.venue.Auth;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.api.ACoviaAPI;
import covia.venue.api.ApiErrors;
import covia.venue.auth.AuthResult;
import covia.venue.auth.VenueAuthenticator;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.security.Roles;
import io.javalin.security.RouteRole;
import io.javalin.websocket.WsContext;

/**
 * Middleware for extracting caller identity from JWT bearer tokens.
 *
 * Supports three verification modes:
 * 1. Self-issued EdDSA JWTs: the kid header encodes the signer's public key.
 *    The sub claim is either the matching did:key or a local named-user DID
 *    whose venue-owned authentication record admits that key.
 * 2. Venue-signed JWTs: signed by the venue's own key. The sub claim contains
 *    the user's DID (e.g. did:web:venue.host:u:alice).
 * 3. External provider RS256 JWTs: verified against configured OAuth provider
 *    JWKS endpoints. The email or sub claim is extracted as identity.
 *
 * Anonymous requests (no Authorization header) are allowed when
 * {@code auth.public.enabled} is true. Otherwise, requests without a valid
 * token are rejected with 401.
 */
public class AuthMiddleware {

	private static final Logger log = LoggerFactory.getLogger(AuthMiddleware.class);

	static final String AUTHENTICATED_IDENTITY_ATTR = "authenticatedIdentity";
	static final String CALLER_DID_ATTR = "callerDID";
	/** The reference of the access token a request presented, when it presented one. */
	static final String TOKEN_ATTR = "accessToken";
	private static final AString HTTP = Strings.intern("http");
	private static final AString RELAY = Strings.intern("relay");
	private static final AString MCP = Strings.intern("mcp");
	private static final AString A2A = Strings.intern("a2a");
	private static final AString ACCESS_TOKEN = Strings.intern("accessToken");

	/** Why a presented access token is refused: unknown, deleted, expired or replaced alike. */
	public static final String TOKEN_NOT_RECOGNISED = "Access token not recognised";

	/** Why a standing access token is refused on a route: it has no entry for the access point there, or that is not running. */
	public static final String TOKEN_NOT_ACCEPTED = "This access token is not accepted at %s";
	// Per-instance state. Was static, which made running multiple VenueServers
	// in the same JVM (production multi-tenant, parallel test classes) racy:
	// every register() call would trample the previous instance's fields,
	// causing requests to be attributed to the wrong venue's public DID
	// and 403'd by AccessControl on cross-venue job lookups.
	private final AString publicDID;
	private final boolean publicAccessEnabled;
	private final Engine engine;
	private final VenueAuthenticator authenticator;
	/** Per-address backpressure on credential checks (covia#539); null when rate limiting is off. */
	private final AuthThrottle throttle;

	private AuthMiddleware(Engine engine, VenueAuthenticator authenticator) {
		this.engine = engine;
		this.authenticator = authenticator;
		this.publicDID = engine.publicPrincipal();
		Auth auth = engine.getAuth();
		this.publicAccessEnabled = auth.isPublicAccessEnabled();
		Config config = engine.config();
		this.throttle = config.isRateLimitEnabled()
			? new AuthThrottle(config.getTrustedProxies(), config.getAuthFailureBurst(),
				config.getAuthFailuresPerMinute(), config.getAuthConcurrency(), config.getRateLimitBlockMs())
			: null;
	}

	/**
	 * Register role-selected auth middleware. Each call creates a fresh
	 * {@link AuthMiddleware} instance bound to the supplied venue identity.
	 * Only endpoints carrying an authentication-related
	 * {@link VenueRouteFeature} are inspected, so multiple VenueServers in the
	 * same JVM do not share state and embedder routes stay independent.
	 *
	 * @param routes Javalin routes configuration
	 * @param engine venue engine providing identity, authentication and user admission
	 * @return The constructed middleware instance (rarely needed by callers,
	 *         but useful for tests).
	 */
	public static AuthMiddleware register(RoutesConfig routes, Engine engine) {
		return register(routes, engine, new VenueAuthenticator(engine));
	}

	/** Registers middleware backed by the venue's shared authenticator. */
	public static AuthMiddleware register(RoutesConfig routes, Engine engine,
			VenueAuthenticator authenticator) {
		AuthMiddleware mw = new AuthMiddleware(engine, authenticator);
		routes.beforeMatched(mw::extractMatchedIdentity);
		WebSocketPolicy.before(routes, mw::extractMatchedIdentity);
		return mw;
	}

	/**
	 * Applies authentication only when the matched endpoint explicitly requests
	 * a Covia route feature. An unmarked route is wholly extender-owned: bearer
	 * headers are not inspected and no venue user is admitted.
	 */
	private void extractMatchedIdentity(Context ctx) {
		VenueAuthenticator.bindEngine(ctx, engine);
		Set<RouteRole> roles = ctx.routeRoles();
		if (VenueRouteFeature.has(roles, VenueRouteFeature.COVIA_MCP)) {
			Config config = engine.config();
			extractMCPIdentity(ctx, config.isMCPAuthRequired(),
				config.getMCPAllowedDids());
			return;
		}
		if (VenueRouteFeature.has(roles, VenueRouteFeature.COVIA_DISCOVERY)) {
			// Discovery answers strangers even on a private venue; a presented
			// bearer must still authenticate and admit, as on any native route.
			extractIdentity(ctx, true, null, true);
			return;
		}
		if (VenueRouteFeature.has(roles, VenueRouteFeature.COVIA_A2A)) {
			extractIdentity(ctx, publicAccessEnabled, null, true, A2AAdapter.ACCESS_POINT);
			return;
		}
		if (VenueRouteFeature.has(roles, VenueRouteFeature.COVIA_API)) {
			extractIdentity(ctx, publicAccessEnabled, null, true);
			return;
		}
		if (VenueRouteFeature.has(roles, VenueRouteFeature.ADMITTED_USER)) {
			extractIdentity(ctx, false, null, true);
			return;
		}
		if (VenueRouteFeature.has(roles,
				VenueRouteFeature.AUTHENTICATED_IDENTITY)) {
			extractIdentity(ctx, false, null, false);
		}
	}

	/**
	 * Attribute an unauthenticated request to the venue's public DID, whose scope
	 * {@link #callerContext} applies ({@code auth.public.caps}). While public
	 * access is off the request stays anonymous: only COVIA_DISCOVERY routes
	 * such as /api/v1/status reach here then, so a client can find and verify
	 * the venue before it authenticates.
	 */
	private void markPublic(Context ctx) {
		if (publicAccessEnabled) ctx.attribute(CALLER_DID_ATTR, publicDID);
	}

	/**
	 * Records the credential identity and its mapped venue user, optionally
	 * admitting the latter as a Covia venue user.
	 */
	private boolean admitAuthenticated(Context ctx, AString venueUserDID) {
		try {
			engine.admitUser(venueUserDID);
			return true;
		} catch (AuthException e) {
			reject(ctx, 403, e.getMessage());
			return false;
		}
	}

	private void extractMCPIdentity(Context ctx, boolean required, Set<String> allowedDids) {
		// Through a relay a caller always signs in: it may be anyone, and this venue's address means nothing to it
		boolean relayed = RelayedRequests.isRelayed(ctx);
		String resourceMetadata = relayed ? null
			: ACoviaAPI.getExternalBaseUrl(ctx, null, engine.config().getTrustedProxies())
				+ "/.well-known/oauth-protected-resource/mcp";
		extractIdentity(ctx, !required && publicAccessEnabled && !relayed, resourceMetadata,
			true, MCPAdapter.ACCESS_POINT);
		AString venueUserDID = getVenueUserDID(ctx);
		if (venueUserDID == null) return; // authentication already rejected the request
		if (!allowedDids.isEmpty() && !allowedDids.contains(venueUserDID.toString())) {
			reject(ctx, 403, "Caller DID is not allowed to use MCP");
		}
	}

	/**
	 * Emit the same JSON error envelope used by Covia API handlers. Middleware
	 * rejects before an endpoint handler (and often before a Job exists), so it
	 * must render the response itself rather than relying on endpoint error handling.
	 */
	private void reject(Context ctx, int status, String message) {
		// RFC 7235: a 401 names its challenge; the MCP path has already set a richer one.
		if (status == 401 && ctx.res().getHeader("WWW-Authenticate") == null) ctx.header("WWW-Authenticate", "Bearer");
		ApiErrors.write(ctx, status, message);
		ctx.skipRemainingHandlers();
	}

	private void rejectUnauthorized(Context ctx, String message, String resourceMetadata) {
		if (resourceMetadata != null) {
			ctx.header("WWW-Authenticate",
				"Bearer resource_metadata=\"" + resourceMetadata + "\"");
		}
		reject(ctx, 401, message);
	}

	private void extractIdentity(Context ctx, boolean allowPublic,
			String resourceMetadata, boolean admitUser) {
		extractIdentity(ctx, allowPublic, resourceMetadata, admitUser, null);
	}

	/**
	 * As above; on a route that is access point {@code tokenAccess}, an access
	 * token's bearer ({@link AccessTokens#isBearer}) is recognised by the
	 * venue's token store instead of venue authentication
	 * ({@link #authenticateToken}). Null for a route that accepts no tokens.
	 */
	private void extractIdentity(Context ctx, boolean allowPublic,
			String resourceMetadata, boolean admitUser, AString tokenAccess) {
		String auth = ctx.header("Authorization");
		if (auth == null || !auth.startsWith("Bearer ")) {
			if (!allowPublic) {
				rejectUnauthorized(ctx, "Authentication required", resourceMetadata);
			} else {
				markPublic(ctx);
			}
			return;
		}

		String token = auth.substring(7).trim();
		if (token.isEmpty()) {
			if (!allowPublic) {
				rejectUnauthorized(ctx, "Authentication required", resourceMetadata);
			} else {
				markPublic(ctx);
			}
			return;
		}

		// A credential is presented: charge its address (covia#539). Over budget
		// means no verification at all; otherwise take the address's in-flight
		// slot so it cannot fan out DID resolution in parallel.
		String ip = RelayedRequests.clientAddress(ctx, engine.config().getTrustedProxies());
		Audit audit = engine.audit();
		Semaphore slot = null;
		if (throttle != null) {
			long retry = throttle.overBudgetRetryAfter(ip);
			if (retry > 0) {
				audit.event(Audit.AUTH_THROTTLED, Audit.K_IP, ip, Audit.K_REASON, "failure budget spent");
				rejectTooMany(ctx, retry, AuthThrottle.TOO_MANY_FAILURES + retry + "s");
				return;
			}
			slot = throttle.acquire(ip);
			if (slot == null) {
				audit.event(Audit.AUTH_THROTTLED, Audit.K_IP, ip, Audit.K_REASON, "concurrent attempts");
				rejectTooMany(ctx, 1, AuthThrottle.TOO_MANY_CONCURRENT);
				return;
			}
		}
		try {
			AString venueUserDID = (tokenAccess != null && AccessTokens.isBearer(token))
				? authenticateToken(ctx, token, tokenAccess)
				: authenticator.authenticate(ctx, Strings.create(token));
			audit.event(Audit.AUTH_SUCCESS, Audit.K_DID, venueUserDID,
				Audit.K_IDENTITY, getAuthenticatedIdentity(ctx), Audit.K_IP, ip);
			if (admitUser && !admitAuthenticated(ctx, venueUserDID)) return;
		} catch (AuthException e) {
			if (throttle != null) throttle.recordFailure(ip);
			// The reason describes the presented credential, never its bytes (#548).
			audit.event(Audit.AUTH_FAILURE, Audit.K_IP, ip, Audit.K_REASON, e.getMessage());
			log.debug("Bearer token rejected: {}", e.getMessage());
			rejectUnauthorized(ctx, e.getMessage(), resourceMetadata);
		} finally {
			if (slot != null) slot.release();
		}
	}

	/**
	 * Recognises an access token's bearer (ACCESS_TOKENS.md) on a route that is
	 * access point {@code point}: the token must stand, so be neither deleted,
	 * expired nor replaced, and be accepted there, with an entry for that
	 * access point while it runs. The request's caller is the token's issuer
	 * and its venue user the token's namespace; what it may do is the token's
	 * context ({@link #callerContext}).
	 *
	 * @return the venue user, the token's namespace
	 * @throws AuthException when no standing token has this bearer, or it is not accepted here
	 */
	private AString authenticateToken(Context ctx, String bearer, AString point) {
		AccessTokens tokens = engine.tokens();
		AMap<AString, ACell> reference = (tokens == null) ? null : tokens.lookup(bearer);
		AccessToken token = engine.resolveToken(reference);
		if (token == null) throw new AuthException(TOKEN_NOT_RECOGNISED);
		if (!token.accepts(point) || TokenAdapter.accessPoint(engine, point) == null) {
			throw new AuthException(TOKEN_NOT_ACCEPTED.formatted(point));
		}
		tokens.used(token, engine.currentTimestamp().longValue());
		ctx.attribute(TOKEN_ATTR, reference);
		setRequestIdentity(ctx, token.issuer(), token.owner());
		return token.owner();
	}

	/** The reference of the access token the request presented, or null when it presented none. */
	public static AMap<AString, ACell> getToken(Context ctx) {
		return (ctx == null) ? null : ctx.attribute(TOKEN_ATTR);
	}

	private void rejectTooMany(Context ctx, long retryAfterSeconds, String message) {
		ctx.header("Retry-After", Long.toString(retryAfterSeconds));
		reject(ctx, 429, message);
	}

	/** The authentication throttle in force, or null when rate limiting is off — for tests and status. */
	public AuthThrottle throttle() {
		return throttle;
	}

	/**
	 * Set the two identities for a request authenticated by embedder-owned
	 * middleware. This is an attribution seam, not an authentication or admission
	 * operation: the extender must first verify the credential and decide which
	 * existing venue user it maps to.
	 *
	 * <p>Covia-native authorization, job ownership, rate limiting and
	 * {@link #callerContext} use {@code venueUserDID}. The separately retained
	 * {@code authenticatedIdentity} is available to extension handlers and logs
	 * without changing who acts inside the venue.</p>
	 *
	 * @param ctx Javalin request context
	 * @param authenticatedIdentity principal proven by the credential
	 * @param venueUserDID local venue user represented by that principal
	 */
	public static void setRequestIdentity(Context ctx,
			AString authenticatedIdentity, AString venueUserDID) {
		VenueAuthenticator.setRequestIdentity(ctx, authenticatedIdentity, venueUserDID);
	}

	/**
	 * Get the identity directly proven by the request credential. For a named
	 * user key this is the key's {@code did:key}; it can differ from
	 * {@link #getVenueUserDID(Context)}.
	 *
	 * @return authenticated identity, or null for public/unauthenticated routes
	 */
	public static AString getAuthenticatedIdentity(Context ctx) {
		return ctx.attribute(AUTHENTICATED_IDENTITY_ATTR);
	}

	/**
	 * Get the local venue user represented by this request. This is the identity
	 * used for admission, authorization and job ownership.
	 */
	public static AString getVenueUserDID(Context ctx) {
		return ctx.attribute(CALLER_DID_ATTR);
	}

	/**
	 * Get the effective caller DID from the request context.
	 * Always non-null for requests that pass through the middleware when
	 * public access is enabled (anonymous requests get the venue's public DID).
	 *
	 * <p>This compatibility name returns the venue user, not necessarily the
	 * identity that directly authenticated. New extension code should use
	 * {@link #getAuthenticatedIdentity(Context)} and
	 * {@link #getVenueUserDID(Context)} explicitly.</p>
	 *
	 * @param ctx Javalin context
	 * @return Caller DID as AString, or null if auth was required and missing
	 */
	public static AString getCallerDID(Context ctx) {
		return getVenueUserDID(ctx);
	}

	/**
	 * Builds the base {@link RequestContext} for an inbound request: its caller
	 * as it acts now in its own namespace ({@link Engine#context(AString)}), so
	 * an anonymous caller holds the public scope and an agent-shaped subject
	 * holds nothing. Transport-token authority ({@link #withTransportGrants}) is
	 * layered on after. Null-safe: a null Javalin context (e.g. an MCP call with
	 * no HTTP context) or a request with no caller yields
	 * {@link RequestContext#ANONYMOUS}.
	 * The first route record retains the transport, the endpoint's protocol
	 * where known, and the verified credential class. These are provenance,
	 * not additional authority or evidence of personal approval.
	 *
	 * @param ctx Javalin context, or null
	 * @return the caller's request context with its grant scope applied
	 * @throws IllegalStateException for a caller on a request no venue serves
	 */
	public static RequestContext callerContext(Context ctx) {
		if (ctx == null) return RequestContext.ANONYMOUS;
		return callerContext(getCallerDID(ctx), VenueAuthenticator.engineOf(ctx), getToken(ctx),
			VenueAuthenticator.resultOf(ctx), RelayedRequests.isRelayed(ctx) ? RELAY : HTTP, ctx.routeRoles());
	}

	/**
	 * As {@link #callerContext(Context)}, for a message on an open WebSocket.
	 * The caller is whoever the request that opened it proved to be; that
	 * credential is not checked again, and may have expired since. What the
	 * caller may do is worked out now, so a handler asks for this each time it
	 * acts and never keeps it.
	 *
	 * @param socket the socket's context
	 * @return the caller's request context with its grant scope applied
	 */
	public static RequestContext callerContext(WsContext socket) {
		Roles roles = socket.endpoint().metadata(Roles.class);
		return callerContext(socket.attribute(CALLER_DID_ATTR), VenueAuthenticator.engineOf(socket),
			socket.attribute(TOKEN_ATTR), VenueAuthenticator.resultOf(socket), HTTP,
			(roles == null) ? Set.of() : roles.getRoles());
	}

	private static RequestContext callerContext(AString caller, Engine engine, AMap<AString, ACell> token,
			AuthResult result, AString transport, Set<RouteRole> roles) {
		if (caller == null) return RequestContext.ANONYMOUS;
		if (engine == null) throw new ConfigurationException(NO_VENUE);
		AString credentialType = (token != null) ? ACCESS_TOKEN
			: (result == null || result.credential() == null) ? null : result.credential().type();
		AString protocol = VenueRouteFeature.has(roles, VenueRouteFeature.COVIA_MCP) ? MCP
			: VenueRouteFeature.has(roles, VenueRouteFeature.COVIA_A2A) ? A2A : null;
		return engine.requestContext(caller, token, transport, protocol, credentialType);
	}

	/** Why a request's caller has no context: no venue's middleware or authenticator bound it. */
	public static final String NO_VENUE = "No venue serves this request: its caller was not bound by a venue's middleware or authenticator";

	/**
	 * The {@code ucans} array of a request body or tool arguments, in the vector
	 * shape {@link Engine#withTransportGrants} takes.
	 *
	 * @param request the request body, or null
	 * @return the presented proofs, or null when there are none
	 * @throws InvalidInputException if {@code ucans} is present but not an array
	 */
	public static AVector<ACell> bodyUcans(ACell request) {
		ACell ucans = RT.getIn(request, Fields.UCANS);
		if (ucans == null) return null;
		AVector<ACell> vector = RT.ensureVector(ucans);
		if (vector == null) throw new InvalidInputException(UCANS_NOT_ARRAY);
		return vector;
	}

	/** Why a request's {@code ucans} field was refused. */
	public static final String UCANS_NOT_ARRAY = "'ucans' must be an array of UCAN tokens";

	/**
	 * Raw JWT strings from the {@code X-Covia-Ucans} header (comma-separated),
	 * in the same vector shape as the request-body {@code ucans} array —
	 * verified downstream by {@link Engine#withTransportGrants} exactly like the body
	 * envelope. The header channel exists for body-less requests (job
	 * observation GETs): without it a federated hop can invoke a remote job
	 * but never observe it. Returns null when the header is absent or empty.
	 */
	public static AVector<ACell> headerUcans(Context ctx) {
		String h = ctx.header(covia.grid.client.VenueHTTP.UCANS_HEADER);
		if (h == null || h.isBlank()) return null;
		AVector<ACell> v = Vectors.empty();
		for (String part : h.split(",")) {
			String t = part.trim();
			if (!t.isEmpty()) v = v.conj(Strings.create(t));
		}
		return v.isEmpty() ? null : v;
	}

}
