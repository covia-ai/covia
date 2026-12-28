package covia.adapter;

import java.util.concurrent.CompletableFuture;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.auth.ucan.Capability;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.IntegrityException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnsupportedException;
import covia.api.Abilities;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.SecretStore;
import covia.venue.User;
import covia.venue.Audit;
import covia.venue.VenueJob;

/**
 * Adapter for secret store operations.
 *
 * <p>Discovery and management use the existing per-user encrypted store.
 * Plaintext extraction is restricted to direct owner calls.</p>
 */
public class SecretAdapter extends AAdapter {

	private static final AString K_NAMES = Strings.intern("names");
	private static final AString K_PREFIX = Strings.intern("prefix");
	private static final AString K_NEXT_OFFSET = Strings.intern("nextOffset");
	private static final AString EXTRACT = Strings.intern("extract");
	public static final String AUTH_REQUIRED = "Secret operations require an authenticated caller";
	public static final String NAME_REQUIRED = "name is required";
	public static final String INVALID_NAME = "name must be a single secret name, not a path or control text";
	public static final String VALUE_REQUIRED = "value is required";
	public static final String INVALID_OVERWRITE = "overwrite must be a boolean";
	public static final String INVALID_INPUT = "Secret operation input must be an object";
	public static final String INVALID_PREFIX = "prefix must be a string";
	public static final String INVALID_PAGE = "offset must be a non-negative integer and limit an integer from 1 to 1000";
	public static final String UNKNOWN_OPERATION = "Unknown secret operation: ";
	public static final String EXTRACT_DIRECT_ONLY = "Secret extraction requires a direct owner run with no recorded job, agent or session context";
	public static final String EXTRACT_DEFINITION_REQUIRED = "Secret extraction requires the published operation definition";
	public static final String EXTRACT_NOT_PUBLIC = "The public principal's secrets are provisioned by the operator: they can be used under a grant, never extracted";
	public static final String SECRET_EXISTS = "Secret already exists; pass overwrite:true to replace it";
	public static final String SECRET_UNAVAILABLE = "Secret does not exist";
	public static final String SECRET_INTEGRITY = "Secret failed its integrity check, so it cannot be extracted. The "
		+ "venue operator has been told; set it again with secret:set";

	@Override
	public String getName() {
		return "secret";
	}

	@Override
	public String getDescription() {
		return "Manages encrypted secrets in the caller's per-user secret store. "
			+ "Lists names, stores and deletes credentials, and supports restricted owner-only plaintext extraction.";
	}

	@Override
	protected void installAssets() {
		// The adapter's own skill: v/skills/secrets lives and dies with this adapter.
		installSkill("auth/secrets", "/skills/secrets.json");
		installAsset("secret/set",     "/adapters/secret/set.json");
		installAsset("secret/list",    "/adapters/secret/list.json");
		installAsset("secret/delete",  "/adapters/secret/delete.json");
		installAsset("secret/extract", "/adapters/secret/extract.json");
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		AString callerDID = ctx.getAuthorityDID();
		if (callerDID == null) {
			return CompletableFuture.failedFuture(
				new AuthException(AUTH_REQUIRED));
		}

		String op = getSubOperation(meta);
		try {
			if (!(input instanceof AMap) && !(input == null && "list".equals(op))) {
				throw new InvalidInputException(INVALID_INPUT);
			}
			switch (op) {
				case "set":
					return CompletableFuture.supplyAsync(() -> handleSet(ctx, input), VIRTUAL_EXECUTOR);
				case "extract":
					return CompletableFuture.completedFuture(handleExtract(ctx, meta, input));
				case "list":
					return CompletableFuture.completedFuture(handleList(ctx, input));
				case "delete":
					return CompletableFuture.completedFuture(handleDelete(ctx, input));
				default:
					return CompletableFuture.failedFuture(
						new UnsupportedException(UNKNOWN_OPERATION + op));
			}
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	private ACell handleSet(RequestContext ctx, ACell input) {
		AString name = name(input);

		AString value = RT.ensureString(RT.getIn(input, Fields.VALUE));
		if (value == null) throw new InvalidInputException(VALUE_REQUIRED);
		ACell overwriteValue = RT.getIn(input, Fields.OVERWRITE);
		if (overwriteValue != null && !(overwriteValue instanceof CVMBool)) {
			throw new InvalidInputException(INVALID_OVERWRITE);
		}
		boolean overwrite = CVMBool.TRUE.equals(overwriteValue);

		storeSecret(engine, ctx, name, value, overwrite);
		return Maps.of(Fields.NAME, name, Fields.STORED, CVMBool.TRUE);
	}

	/**
	 * Names in the caller's secret store, behind {@code secret:list}'s own read
	 * check. Shared by the operation and the job-free {@code GET /api/v1/secrets}.
	 */
	public AVector<AString> listNames(RequestContext ctx) {
		User user = engine.getVenueState().users().user(ctx.getUserDID());
		engine.requireResourceAccess(ctx, Strings.create("s/"), Capability.CRUD_READ);
		return user == null ? Vectors.empty() : user.secrets().list();
	}

	private ACell handleList(RequestContext ctx, ACell input) {
		AVector<AString> names = listNames(ctx);
		ACell filter = RT.getIn(input, K_PREFIX);
		if (filter != null && !(filter instanceof AString)) throw new InvalidInputException(INVALID_PREFIX);
		String prefix = filter == null ? "" : filter.toString();
		long offset = pageNumber(input, Fields.OFFSET, 0, Long.MAX_VALUE);
		long limit = pageNumber(input, Fields.LIMIT, 100, 1000);
		if (limit == 0) throw new InvalidInputException(INVALID_PAGE);
		AVector<AString> page = Vectors.empty();
		long total = 0;
		for (AString name : names) {
			if (!name.toString().startsWith(prefix)) continue;
			if (total++ >= offset && page.count() < limit) page = page.append(name);
		}
		AMap<AString, ACell> result = Maps.of(K_NAMES, page, Fields.TOTAL, total, Fields.OFFSET, offset);
		if (offset < total && page.count() < total - offset) result = result.assoc(K_NEXT_OFFSET, CVMLong.create(offset + page.count()));
		return result;
	}

	/** A page bound of a listing: {@code key}'s value, or {@code fallback}; shared with {@code crypto:list-keys}. */
	static long pageNumber(ACell input, AString key, long fallback, long maximum) {
		ACell value = RT.getIn(input, key);
		if (value == null) return fallback;
		if (!(value instanceof CVMLong n) || n.longValue() < 0 || n.longValue() > maximum) throw new InvalidInputException(INVALID_PAGE);
		return n.longValue();
	}

	private ACell handleDelete(RequestContext ctx, ACell input) {
		AString name = name(input);
		User user = engine.getVenueState().users().user(ctx.getUserDID());
		engine.requireResourceAccess(ctx, resource(name), Capability.CRUD_DELETE);
		boolean deleted = user != null && user.secrets().deleteIfPresent(name);
		if (deleted) engine.audit().event(Audit.SECRET_DELETE, ctx,
			Audit.K_NAME, name, Audit.K_TARGET, ctx.getUserDID());
		return Maps.of(Fields.NAME, name, Fields.DELETED, CVMBool.create(deleted));
	}

	private ACell handleExtract(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		AString name = name(input);
		try {
			// Anonymous callers act as the public principal, whose store holds the
			// operator's shared keys. Even unrestricted public access never reads them out.
			if (engine.isPublicPrincipal(ctx.getUserDID())) throw new AuthException(EXTRACT_NOT_PUBLIC);
			// Plaintext leaves only for the owner in person
			if (!(ctx.getJob() instanceof VenueJob job) || !job.isDirectRun()
					|| ctx.getExecutionScope().agentId() != null || ctx.getExecutionScope().sessionId() != null || ctx.getExecutionScope().taskId() != null
					|| engine.inPersonDenial(ctx) != null) throw new AuthException(EXTRACT_DIRECT_ONLY);
			User user = engine.getVenueState().users().user(ctx.getUserDID());
			engine.requireResourceAccess(ctx, resource(name), Abilities.SECRET_EXTRACT);
			// A caller-controlled output schema could put plaintext in validation logs.
			// Use the adapter-owned definition, including its safe output schema.
			if (!getOperations().get(EXTRACT).get(Fields.OPERATION).equals(meta.get(Fields.OPERATION))) {
				throw new AuthException(EXTRACT_DEFINITION_REQUIRED);
			}
			AString value;
			try {
				value = user == null ? null : user.secrets().decrypt(name, SecretStore.keys(engine.getKeyPair()));
			} catch (IntegrityException e) { throw IntegrityException.found(SECRET_INTEGRITY, ctx.getUserDID(), e); }
			if (value == null) throw new NotFoundException(SECRET_UNAVAILABLE, name.toString());
			engine.audit().event(Audit.SECRET_EXTRACT, ctx, Audit.K_NAME, name, Audit.K_OUTCOME, Audit.OK);
			return Maps.of(Fields.NAME, name, Fields.VALUE, value);
		} catch (RuntimeException e) {
			engine.audit().event(Audit.SECRET_EXTRACT, ctx, Audit.K_NAME, name, Audit.K_OUTCOME, Audit.FAILED);
			throw e;
		}
	}

	private static AString resource(AString name) { return Strings.create("s/" + name); }

	private static AString name(ACell input) {
		AString name = RT.ensureString(RT.getIn(input, Fields.NAME));
		validateName(name);
		return name;
	}

	private static void validateName(AString name) {
		if (name == null || name.toString().isBlank()) throw new InvalidInputException(NAME_REQUIRED);
		String s = name.toString();
		if (s.contains("/") || s.contains("\\") || s.equals(".") || s.equals("..")
				|| s.codePoints().anyMatch(Character::isISOControl)) throw new InvalidInputException(INVALID_NAME);
	}

	/** Shared secret-write boundary for operations that generate credentials
	 * without ever returning their plaintext. The capability check and
	 * collision rule therefore cannot drift from {@code secret:set}. */
	static void storeSecret(Engine engine, RequestContext ctx, AString name,
			AString value, boolean overwrite) {
		if (ctx.getAuthorityDID() == null) {
			throw new AuthException(AUTH_REQUIRED);
		}
		validateName(name);
		// Bind first so a replacement account cannot receive this request's write.
		SecretStore store = engine.getVenueState().users().secrets(ctx.getUserDID());
		// Pin the capability to the action: writing a secret requires
		// secret/write on the secret resource. A null grant scope (authenticated /
		// internal) is unrestricted; a read-only scope (the public profile)
		// is denied here — closing the unauthenticated secret-write gap (#148).
		engine.requireAuthority(ctx, Strings.create("s/" + name), Abilities.SECRET_WRITE);

		// Secrets live in the user's store; an agent writes into its owner's,
		// gated above by secret/write in its capability scope.
		SecretStore.Keys keys = SecretStore.keys(engine.getKeyPair());
		if (overwrite) {
			store.store(name, value, keys);
		} else if (!store.storeIfAbsent(name, value, keys)) {
			throw new ConflictException(SECRET_EXISTS);
		}
		// The name only, never the value.
		engine.audit().event(covia.venue.Audit.SECRET_WRITE, ctx,
			covia.venue.Audit.K_NAME, name, covia.venue.Audit.K_TARGET, ctx.getUserDID());
	}
}
