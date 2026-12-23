package covia.venue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.spi.LoggingEventBuilder;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.util.JSON;
import covia.adapter.callable.CallableAdapter;
import covia.api.Fields;

/**
 * The venue's security audit trail (covia#538): one INFO line per
 * security-relevant event on the logger named {@value #LOGGER}, so an operator
 * can route and retain it apart from operational logs.
 *
 * <p>Off unless the venue's config sets {@code logging.audit: true}. With it
 * off nothing is emitted and the call sites cost a boolean check. Events are
 * key-value pairs ({@code event}, {@code venue}, then the event's own keys):
 * the text pattern renders them through {@code %kvp}, the JSON profile as
 * fields.</p>
 *
 * <p>What an event may carry is deliberately minimal, because audit lines are
 * kept far longer than operational ones: DIDs, a client address, names,
 * outcomes and refusal reasons. Never a token, a secret value, an email or
 * any content. Refusal reasons are safe by construction — they describe the
 * presented credential only, never its bytes (covia#548).</p>
 */
public final class Audit {

	/** The logger name operators route on. */
	public static final String LOGGER = "AUDIT";

	// Event names: the audit vocabulary. Tests assert against these.
	public static final String AUTH_SUCCESS = "auth.success";
	public static final String AUTH_FAILURE = "auth.failure";
	public static final String AUTH_THROTTLED = "auth.throttled";
	public static final String LOGIN = "login";
	public static final String TOKEN_ISSUED = "token.issued";
	public static final String USER_CREATE = "user.create";
	public static final String USER_DELETE = "user.delete";
	public static final String USER_SUDO = "user.sudo";
	public static final String USER_EXPORT = "user.export";
	public static final String USER_IMPORT = "user.import";
	public static final String USER_CLONE = "user.clone";
	public static final String KEY_ADD = "auth.key.add";
	public static final String KEY_REVOKE = "auth.key.revoke";
	public static final String SECRET_WRITE = "secret.write";
	public static final String SECRET_DELETE = "secret.delete";
	public static final String SECRET_EXTRACT = "secret.extract";
	/** A key or mnemonic put into a keyring (HELD_KEYS.md). */
	public static final String KEYRING_ADD = "keyring.add";
	public static final String KEYRING_REMOVE = "keyring.remove";
	/** A held key or mnemonic used: signing, decrypting or deriving. */
	public static final String KEYRING_USE = "keyring.use";
	public static final String VENUE_GC = "venue.gc";
	public static final String VENUE_RESTART = "venue.restart";
	public static final String VENUE_ADMIN = "venue.admin";

	// Keys events carry.
	public static final String K_EVENT = "event";
	public static final String K_VENUE = "venue";
	public static final String K_DID = "did";
	/** The principal a request authenticated as, where it is not {@link #K_DID}: a delegate under admin/sudo. */
	public static final String K_ORIGIN = "origin";
	/** The callables' calls a request came through, as {@code callable} and {@code caller} of each, outermost first. */
	public static final String K_CALLED_THROUGH = Fields.CALLED_THROUGH.toString();
	public static final String K_IDENTITY = "identity";
	public static final String K_IP = "ip";
	public static final String K_REASON = "reason";
	public static final String K_OUTCOME = "outcome";
	public static final String K_TYPE = "type";
	public static final String K_SUBJECT = "subject";
	public static final String K_EXP = "exp";
	public static final String K_TARGET = "target";
	public static final String K_NAME = "name";
	public static final String K_OPERATION = "operation";
	/** The identity whose keyring an event touched. */
	public static final String K_HOLDER = "holder";
	/** A held key or mnemonic, by its public key in multibase form. */
	public static final String K_KEY = "key";
	public static final String K_ABILITY = "ability";
	/** Same key the request log puts in the MDC. */
	public static final String K_REQUEST_ID = "requestId";

	public static final String OK = "ok";
	public static final String FAILED = "failed";

	private static final Logger log = LoggerFactory.getLogger(LOGGER);

	/** An audit trail that records nothing. */
	public static final Audit OFF = new Audit(false, null);

	private final boolean enabled;
	private final String venue;

	Audit(boolean enabled, String venue) {
		this.enabled = enabled;
		this.venue = venue;
	}

	/** Whether this venue records audit events. */
	public boolean enabled() {
		return enabled;
	}

	/**
	 * Record one event of request {@code ctx}: the principal it acts as
	 * ({@link #K_DID}) and, where that is not the request's origin, the origin
	 * ({@link #K_ORIGIN}), so a delegate acting as a user stays visible, and
	 * the callables' calls it came through and who made each
	 * ({@link #K_CALLED_THROUGH}), as JSON, so a call never reads as its
	 * callable's issuer acting alone. {@code keyValues} as for {@link #event(String, Object...)}.
	 */
	public void event(String event, RequestContext ctx, Object... keyValues) {
		if (!enabled) return;
		AString did = (ctx == null) ? null : ctx.getAuthorityDID();
		AString origin = (ctx == null) ? null : ctx.getOrigin();
		if (origin != null && origin.equals(did)) origin = null;
		AVector<ACell> calledThrough = CallableAdapter.calledThrough(ctx);
		Object[] all = new Object[keyValues.length + 6];
		all[0] = K_DID;
		all[1] = did;
		all[2] = K_ORIGIN;
		all[3] = origin;
		all[4] = K_CALLED_THROUGH;
		all[5] = (calledThrough == null) ? null : JSON.print(calledThrough);
		System.arraycopy(keyValues, 0, all, 6, keyValues.length);
		event(event, all);
	}

	/**
	 * Record one event. {@code keyValues} alternate key and value; a null value
	 * is omitted, so call sites need not branch on optional fields.
	 */
	public void event(String event, Object... keyValues) {
		if (!enabled) return;
		LoggingEventBuilder b = log.atInfo()
			.addKeyValue(K_EVENT, event)
			.addKeyValue(K_VENUE, venue);
		// On a request thread, the id the client was given (covia#547).
		String requestId = MDC.get(K_REQUEST_ID);
		if (requestId != null) b = b.addKeyValue(K_REQUEST_ID, requestId);
		for (int i = 0; i + 1 < keyValues.length; i += 2) {
			Object value = keyValues[i + 1];
			if (value != null) b = b.addKeyValue(String.valueOf(keyValues[i]), String.valueOf(value));
		}
		b.log(event);
	}
}
