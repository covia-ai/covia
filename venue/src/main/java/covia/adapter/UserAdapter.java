package covia.adapter;

import java.util.concurrent.CompletableFuture;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Abilities;
import covia.api.Fields;
import covia.venue.Audit;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnsupportedException;
import covia.lattice.Covia;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.User;
import covia.venue.UserExports;
import covia.venue.Users;
import covia.venue.VenueState;
import covia.venue.VenueJob;

/**
 * Venue user registration and discovery operations.
 *
 * <p>A runtime user ID is always a DID. {@code user:create} accepts any valid
 * DID directly, including self-sovereign did:key identities, or derives a
 * venue-managed did:web identity from a username. Registration is an explicit
 * administrative action; successful authentication alone does not grant it.</p>
 */
public class UserAdapter extends AAdapter {

	private static final AString USERNAME = Strings.intern("username");
	private static final AString REGISTERED = Strings.intern("registered");
	private static final AString STORAGE = Strings.intern("storage");
	private static final AString WORKSPACE = Strings.intern("workspace");
	private static final AString DRIVES = Strings.intern("drives");
	private static final AString CREATED = Fields.CREATED;
	private static final AString USERS = Strings.intern("users");
	private static final AString TOTAL = Strings.intern("total");
	private static final AString ADDED = Strings.intern("added");
	private static final AString REVOKED = Strings.intern("revoked");
	private static final AString EXPORT = Strings.intern("export");
	private static final AString ACCOUNT_KEY = Strings.intern("accountKey");
	private static final AString SECRETS = Strings.intern("secrets");

	/** Refusal of user:create's keys for a named user who already has others. */
	public static final String AUTHENTICATOR_HISTORY =
		"Named user already has authenticator history; use user:authentication-add for rotation";
	public static final String EXPORT_DIRECT_ONLY ="User export requires a direct run with no recorded job, agent or session context";
	public static final String EXPORT_DEFINITION_REQUIRED = "User export requires the published operation definition";
	public static final String INVALID_ACCOUNT_KEY = "accountKey must be a 32-byte Ed25519 public key";
	public static final String INVALID_SECRETS = "secrets must be a boolean";
	public static final String SEED_REF_REQUIRED = "seed must be a secret reference (s/NAME or <did>/s/NAME), never a raw seed";
	public static final String INVALID_SEED = "seed must name a secret holding a 32-byte hexadecimal Ed25519 seed";

	/** The adapter's name, which also names the route record of a call into a user under {@code admin/sudo} ({@link covia.venue.Engine#sudoContext}). */
	public static final String NAME = "user";

	@Override
	public String getName() {
		return NAME;
	}

	@Override
	public String getDescription() {
		return "Explicit venue user registration and discovery. User IDs are arbitrary DIDs; "
			+ "a username is a convenience for creating a venue-managed did:web identity.";
	}

	@Override
	protected void installAssets() {
		// The adapter's own skill: v/skills/users lives and dies with this adapter.
		installSkill("admin/users", "/skills/users.json");
		installAsset("user/create", "/adapters/user/create.json");
		installAsset("user/delete", "/adapters/user/delete.json");
		installAsset("user/export", "/adapters/user/export.json");
		installAsset("user/import", "/adapters/user/import.json");
		installAsset("user/clone", "/adapters/user/clone.json");
		installAsset("user/sudo", "/adapters/user/sudo.json");
		installAsset("user/info", "/adapters/user/info.json");
		installAsset("user/list", "/adapters/user/list.json");
		installAsset("user/authentication-add", "/adapters/user/authentication-add.json");
		installAsset("user/authentication-revoke", "/adapters/user/authentication-revoke.json");
		installAsset("user/authentication-list", "/adapters/user/authentication-list.json");
		installAsset("user/update-config", "/adapters/user/update-config.json");
		installAsset("user/set-config", "/adapters/user/set-config.json");
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx,
			AMap<AString, ACell> meta, ACell input) {
		try {
			input = expandedUsers(input);
		} catch (InvalidInputException e) {
			return CompletableFuture.failedFuture(e);
		}
		String subOperation = getSubOperation(meta);
		String event = switch (subOperation) {
			case "create" -> Audit.USER_CREATE;
			case "delete" -> Audit.USER_DELETE;
			case "export" -> Audit.USER_EXPORT;
			case "import" -> Audit.USER_IMPORT;
			case "clone" -> Audit.USER_CLONE;
			case "sudo" -> Audit.USER_SUDO;
			case "authentication-add" -> Audit.KEY_ADD;
			case "authentication-revoke" -> Audit.KEY_REVOKE;
			default -> null;   // reads are not audited
		};
		CompletableFuture<ACell> result;
		if ("sudo".equals(subOperation)) {
			result = sudo(ctx, input);
		} else try {
			result = CompletableFuture.completedFuture(switch (subOperation) {
				case "create" -> create(ctx, input);
				case "delete" -> engine.deleteUser(ctx, requireDID(RT.ensureString(RT.getIn(input, Fields.DID))));
				case "export" -> export(ctx, meta, input);
				case "import" -> importUser(ctx, input);
				case "clone" -> cloneUser(ctx, input);
				case "info" -> info(ctx, input);
				case "list" -> list(ctx);
				case "authentication-add" -> authenticationAdd(ctx, input);
				case "authentication-revoke" -> authenticationRevoke(ctx, input);
				case "authentication-list" -> authenticationList(ctx, input);
				case "update-config" -> updateConfig(ctx, input);
				case "set-config" -> setConfig(ctx, input);
				default -> throw new UnsupportedException(
					"Unknown user operation: " + subOperation);
			});
		} catch (Exception e) {
			result = CompletableFuture.failedFuture(e);
		}
		if (event != null && engine.audit().enabled()) {
			// The target user, the key, and for sudo the operation run — never its input.
			Object target = RT.getIn(input, "clone".equals(subOperation) ? Fields.TO : Fields.DID);
			Object key = RT.getIn(input, Fields.KEY);
			Object operation = "sudo".equals(subOperation) ? RT.getIn(input, Fields.OPERATION) : null;
			result.whenComplete((r, t) -> engine.audit().event(event, ctx,
				Audit.K_TARGET, target, "key", key,
				Audit.K_OPERATION, operation, Audit.K_OUTCOME, (t == null) ? Audit.OK : Audit.FAILED));
		}
		return result;
	}

	/**
	 * {@code input} with the users it names, {@code did} and clone's
	 * {@code from} and {@code to}, expanded where they arrive
	 * ({@link Engine#expandPrincipal}).
	 */
	private ACell expandedUsers(ACell input) {
		if (!(input instanceof AMap<?, ?> map)) return input;
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> fields = (AMap<AString, ACell>) map;
		for (AString field : new AString[] { Fields.DID, Fields.FROM, Fields.TO }) {
			if (!(fields.get(field) instanceof AString given)) continue;
			AString full = engine.expandPrincipal(given);
			if (full != given) fields = fields.assoc(field, full);
		}
		return fields;
	}

	/** Run one operation as another user, with that user's whole authority ({@link covia.venue.Engine#sudoContext}). */
	private CompletableFuture<ACell> sudo(RequestContext ctx, ACell input) {
		try {
			AString userDID = requireDID(RT.ensureString(RT.getIn(input, Fields.DID)));
			AString operation = RT.ensureString(RT.getIn(input, Fields.OPERATION));
			if (operation == null) throw new InvalidInputException("operation is required");
			RequestContext sudo = engine.sudoContext(ctx, userDID);
			return engine.jobs().runOperation(operation, RT.getIn(input, Fields.INPUT), sudo, false);
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	private ACell create(RequestContext ctx, ACell input) {
		requireVenueUserAuthority(ctx, Abilities.ADMIN_USER_CREATE);
		AString suppliedDID = RT.ensureString(RT.getIn(input, Fields.DID));
		AString username = RT.ensureString(RT.getIn(input, USERNAME));
		AVector<ACell> authenticationKeys =
			RT.ensureVector(RT.getIn(input, Fields.AUTHENTICATION_KEYS));
		if ((suppliedDID == null) == (username == null)) {
			throw new InvalidInputException(
				"Specify exactly one of 'did' or 'username'");
		}
		if (suppliedDID != null && authenticationKeys != null) {
			throw new InvalidInputException(
				"authenticationKeys are supported only for venue-managed usernames");
		}

		AString did;
		if (suppliedDID != null) {
			did = requireDID(suppliedDID);
		} else {
			did = requireDID(engine.managedUserDID(username));
		}
		// A user identity must never be agent-shaped: <owner>:g:<id> resolves to
		// the owner's namespace, so registering one would grant its bearer that
		// account.
		engine.requireNotSubPrincipal(did);

		boolean created = engine.getVenueState().users().create(did);
		if (username != null) {
			engine.getAuth().ensureManagedUser(username, did);
			if (authenticationKeys != null && !engine.getAuth().installFirstAuthenticationKeys(
					username, authenticationKeys, ctx.getAuthorityDID())) {
				// Preserve create's idempotency: a repeated identical request
				// is harmless, but rotation uses the explicit add operation.
				for (long i = 0; i < authenticationKeys.count(); i++) {
					AString key = RT.ensureString(authenticationKeys.get(i));
					if (!engine.getAuth().isAuthenticationKeyActive(username, key)) {
						throw new ConflictException(AUTHENTICATOR_HISTORY);
					}
				}
			}
		}
		return Maps.of(
			Fields.DID, did,
			REGISTERED, CVMBool.TRUE,
			CREATED, CVMBool.create(created));
	}

	/**
	 * A user's whole state as one value. Its result is never recorded: a
	 * recorded job would hold a copy of the user in the caller's own namespace,
	 * and the next export would carry it again.
	 */
	private ACell export(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		if (!(ctx.getJob() instanceof VenueJob job) || !job.isDirectRun()
				|| ctx.getExecutionScope().agentId() != null || ctx.getExecutionScope().sessionId() != null || ctx.getExecutionScope().taskId() != null
				|| engine.inPersonDenial(ctx) != null) throw new AuthException(EXPORT_DIRECT_ONLY);
		// A caller-controlled output schema could put the state in validation logs.
		if (!getOperations().get(EXPORT).get(Fields.OPERATION).equals(meta.get(Fields.OPERATION))) {
			throw new AuthException(EXPORT_DEFINITION_REQUIRED);
		}
		AString did = requireDID(targetDID(ctx, input));
		requireSelfOrVenueUserAuthority(ctx, did, Abilities.ADMIN_USER_EXPORT);
		ACell secrets = RT.getIn(input, SECRETS);
		if (secrets != null && !(secrets instanceof CVMBool)) throw new InvalidInputException(INVALID_SECRETS);
		AccountKey recipient = null;
		ACell suppliedKey = RT.getIn(input, ACCOUNT_KEY);
		if (suppliedKey != null) {
			ABlob key = Blobs.parse(suppliedKey);
			if (key == null || key.count() != AccountKey.LENGTH) throw new InvalidInputException(INVALID_ACCOUNT_KEY);
			recipient = AccountKey.create(key);
		}
		Blob export = new UserExports(engine).exportUser(did, recipient, !CVMBool.FALSE.equals(secrets));
		// Hex, as JSON carries it: the published output is a string, and import reads either form.
		return Maps.of(Fields.DID, did, Fields.VERSION, UserExports.VERSION,
			EXPORT, Strings.create("0x" + export.toHexString()));
	}

	/**
	 * Fills an account from an export. Venue authority only: a user importing
	 * into their own account would find it already holding the import's job.
	 */
	private ACell importUser(RequestContext ctx, ACell input) {
		AString did = requireDID(RT.ensureString(RT.getIn(input, Fields.DID)));
		requireVenueUserAuthority(ctx, Abilities.ADMIN_USER_IMPORT);
		ABlob export = Blobs.parse(RT.getIn(input, EXPORT));
		if (export == null) throw new InvalidInputException(UserExports.NOT_AN_EXPORT);
		boolean created = new UserExports(engine).importUser(export, did, seed(ctx, input));
		return Maps.of(Fields.DID, did, CREATED, CVMBool.create(created));
	}

	private ACell cloneUser(RequestContext ctx, ACell input) {
		AString from = requireDID(RT.ensureString(RT.getIn(input, Fields.FROM)));
		AString to = requireDID(RT.ensureString(RT.getIn(input, Fields.TO)));
		requireSelfOrVenueUserAuthority(ctx, from, Abilities.ADMIN_USER_EXPORT);
		requireVenueUserAuthority(ctx, Abilities.ADMIN_USER_IMPORT);
		boolean created = new UserExports(engine).cloneUser(from, to);
		return Maps.of(Fields.FROM, from, Fields.TO, to, CREATED, CVMBool.create(created));
	}

	/** The key pair named by the optional {@code seed} secret reference. */
	private AKeyPair seed(RequestContext ctx, ACell input) {
		ACell supplied = RT.getIn(input, Fields.SEED);
		if (supplied == null) return null;
		AString ref = RT.ensureString(supplied);
		if (ref == null || !Engine.isSecretRef(ref.toString())) throw new InvalidInputException(SEED_REF_REQUIRED);
		String value = engine.resolveSecret(ref.toString(), ctx);
		ABlob seed = (value == null) ? null : Blobs.parse(value);
		if (seed == null || seed.count() != AKeyPair.SEED_LENGTH) throw new InvalidInputException(INVALID_SEED);
		return AKeyPair.create(seed.toFlatBlob());
	}

	/** Job-free REST reads (#255) call this directly, reusing the same
	 *  capability checks as the {@code user:info} operation. A user reading
	 *  their own entry sees no venue bookkeeping; an operator sees its {@code meta}. */
	public ACell info(RequestContext ctx, ACell input) {
		AString did = RT.ensureString(RT.getIn(expandedUsers(input), Fields.DID));
		if (did == null) did = ctx.getAuthorityDID();
		if (did == null) throw new AuthException("Authentication required");
		did = requireDID(did);
		boolean operator = engine.hasVenueAuthority(ctx, USERS_RESOURCE, Abilities.ADMIN_USER_READ);
		// The user itself with all of its authority, as for managing the user
		if (!operator && !(did.equals(ctx.getAuthorityDID()) && engine.holdsAuthorityOf(ctx, did))) {
			requireVenueUserAuthority(ctx, Abilities.ADMIN_USER_READ);
		}
		ACell summary = currentSummary(engine.getVenueState().users(), did, operator);
		if (summary == null) {
			throw new NotFoundException(VenueState.UNKNOWN_USER + ": " + did, did.toString());
		}
		return summary;
	}

	/**
	 * The summary of the account {@code did} has now, or null if it has none.
	 * An account deleted while it is read has none; one deleted and made again
	 * meanwhile is read afresh. A failure with the account still there is not
	 * a deletion, so it propagates (#756).
	 */
	private ACell currentSummary(Users store, AString did, boolean operator) {
		User user = store.user(did);
		if (user == null) return null;
		try {
			return summary(user, operator);
		} catch (AuthException e) {
			User current = store.user(did);
			if (current == null) return null;
			return summary(current, operator);
		}
	}

	/** Job-free REST reads (#255) call this directly, reusing the same
	 *  capability checks as the {@code user:list} operation. */
	public ACell list(RequestContext ctx) {
		requireVenueUserAuthority(ctx, Abilities.ADMIN_USER_READ);
		Users store = engine.getVenueState().users();
		AMap<AString, ACell> all = store.getAll();
		AVector<ACell> result = Vectors.empty();
		if (all != null) {
			for (var entry : all.entrySet()) {
				ACell summary = currentSummary(store, entry.getKey(), true);
				if (summary != null) result = result.conj(summary);
			}
		}
		return Maps.of(USERS, result, TOTAL, CVMLong.create(result.count()));
	}

	private ACell authenticationAdd(RequestContext ctx, ACell input) {
		AString did = targetManagedUser(ctx, input, Abilities.ADMIN_USER_AUTH_ADD);
		AString id = engine.managedUserName(did);
		AString key = RT.ensureString(RT.getIn(input, Fields.KEY));
		AString label = RT.ensureString(RT.getIn(input, Fields.LABEL));
		if (key == null) throw new InvalidInputException("key is required");
		boolean added = engine.getAuth().addAuthenticationKey(
			id, key, ctx.getAuthorityDID(), label);
		engine.flush();
		return Maps.of(
			Fields.DID, did,
			Fields.KEY, key,
			ADDED, CVMBool.create(added));
	}

	private ACell authenticationRevoke(RequestContext ctx, ACell input) {
		AString did = targetManagedUser(ctx, input, Abilities.ADMIN_USER_AUTH_REVOKE);
		AString id = engine.managedUserName(did);
		AString key = RT.ensureString(RT.getIn(input, Fields.KEY));
		if (key == null) throw new InvalidInputException("key is required");
		boolean revoked = engine.getAuth().revokeAuthenticationKey(
			id, key, ctx.getAuthorityDID(), engine.isDirectVenue(ctx));
		engine.flush();
		return Maps.of(
			Fields.DID, did,
			Fields.KEY, key,
			REVOKED, CVMBool.create(revoked));
	}

	/** Job-free REST reads (#255) call this directly, reusing the same
	 *  capability checks as the {@code user:authentication-list} operation. */
	public ACell authenticationList(RequestContext ctx, ACell input) {
		AString did = requireDID(targetDID(ctx, expandedUsers(input)));
		requireSelfOrVenueUserAuthority(ctx, did, Abilities.ADMIN_USER_READ);
		AString id = engine.managedUserName(did);
		if (id != null) {
			return Maps.of(
				Fields.DID, did,
				Fields.AUTHENTICATION_KEYS, engine.getAuth().getAuthenticationKeys(id));
		}
		// A registered external DID authenticates with its own key, so the venue
		// holds no authenticators for it: the answer is empty, not an error, and
		// clients list every user's authenticators uniformly (#524).
		if (engine.getVenueState().users().user(did) == null) {
			throw new NotFoundException(VenueState.UNKNOWN_USER + ": " + did, did.toString());
		}
		return Maps.of(
			Fields.DID, did,
			Fields.AUTHENTICATION_KEYS, Maps.empty());
	}

	/**
	 * Resolve a local managed-user target. Self-management is allowed only for
	 * the named user itself (never an agent sub-principal); every other target
	 * goes through the venue-rooted user authority seam.
	 */
	private AString targetManagedUser(RequestContext ctx, ACell input, AString ability) {
		AString did = targetDID(ctx, input);
		if (engine.managedUserName(did) == null) {
			throw new UnsupportedException(
				"Authentication keys belong only to venue-managed named users");
		}
		requireSelfOrVenueUserAuthority(ctx, did, ability);
		return did;
	}

	/** The addressed user DID, defaulting to the caller. */
	private AString targetDID(RequestContext ctx, ACell input) {
		AString did = RT.ensureString(RT.getIn(input, Fields.DID));
		if (did == null) did = ctx.getAuthorityDID();
		if (did == null) throw new AuthException("Authentication required");
		return did;
	}

	private void requireSelfOrVenueUserAuthority(RequestContext ctx, AString did, AString ability) {
		// The user itself in person, with all of its authority: not a request an
		// access token narrows, nor one made for the user by another principal
		if (did.equals(ctx.getAuthorityDID()) && engine.inPersonDenial(ctx) == null
				&& ctx.getExecutionScope().agentId() == null && engine.holdsAuthorityOf(ctx, did)) return;
		requireVenueUserAuthority(ctx, ability);
	}

	/** The settings a user may set: the keys their {@code config} may hold. */
	public static final java.util.SortedSet<String> SETTINGS =
		java.util.Collections.unmodifiableSortedSet(new java.util.TreeSet<>(java.util.List.of(Fields.TIMEZONE.toString())));
	public static final String UNKNOWN_SETTING = "'%s' is not a user setting; a user may set: %s";
	public static final String CONFIG_CHANGE_REQUIRED = "Give set, remove or both";
	public static final String SET_AND_REMOVED = "'%s' is both set and removed";
	public static final String SETTINGS_NOT_A_MAP = "%s must be an object of settings";
	public static final String REMOVE_NOT_A_LIST = "remove must be a list of setting names";
	public static final String NULL_SETTING = "'%s' is null: to clear a setting, name it in remove";

	/** Where a user's settings are named as a resource: {@code <did>/config}, a setting {@code <did>/config/<key>}. */
	private static final String CONFIG_RESOURCE = "/config";

	/**
	 * {@code user:update-config}: sets the settings {@code set} gives, each
	 * replacing that setting, and clears those {@code remove} names, keeping
	 * the rest. Needs {@code user/config} on each setting it changes, or
	 * {@code admin/user/config}.
	 */
	private ACell updateConfig(RequestContext ctx, ACell input) {
		AString did = requireDID(targetDID(ctx, input));
		AMap<AString, ACell> set = settings(RT.getIn(input, Fields.SET), Fields.SET.toString());
		ACell removeCell = RT.getIn(input, Fields.REMOVE);
		AVector<ACell> remove = RT.ensureVector(removeCell);
		if (removeCell != null && remove == null) throw new InvalidInputException(REMOVE_NOT_A_LIST);
		if (set == null && remove == null) throw new InvalidInputException(CONFIG_CHANGE_REQUIRED);
		java.util.List<AString> removed = new java.util.ArrayList<>();
		if (remove != null) for (ACell key : remove) {
			AString name = RT.ensureString(key);
			if (name == null) throw new InvalidInputException(REMOVE_NOT_A_LIST);
			requireSetting(name);
			if (set != null && set.containsKey(name)) throw new InvalidInputException(SET_AND_REMOVED.formatted(name));
			removed.add(name);
		}
		if (!engine.hasVenueAuthority(ctx, USERS_RESOURCE, Abilities.ADMIN_USER_CONFIG)) {
			java.util.List<AString> keys = new java.util.ArrayList<>(removed);
			if (set != null) keys.addAll(set.keySet());
			for (AString key : keys) {
				engine.requireAuthority(ctx, Strings.create(did + CONFIG_RESOURCE + "/" + key), Abilities.USER_CONFIG);
			}
		}
		AMap<AString, ACell> sets = set;
		return changeConfig(did, before -> {
			AMap<AString, ACell> after = before;
			for (AString key : removed) after = after.dissoc(key);
			if (sets != null) for (var entry : sets.entrySet()) after = after.assoc(entry.getKey(), entry.getValue());
			return after;
		});
	}

	/**
	 * {@code user:set-config}: replaces the user's settings with
	 * {@code config}, so an empty one clears them all. Needs
	 * {@code user/config} on {@code <did>/config}, or {@code admin/user/config}.
	 */
	private ACell setConfig(RequestContext ctx, ACell input) {
		AString did = requireDID(targetDID(ctx, input));
		AMap<AString, ACell> config = settings(RT.getIn(input, Fields.CONFIG), Fields.CONFIG.toString());
		if (config == null) throw new InvalidInputException(REQUIRED.formatted(Fields.CONFIG));
		if (!engine.hasVenueAuthority(ctx, USERS_RESOURCE, Abilities.ADMIN_USER_CONFIG)) {
			engine.requireAuthority(ctx, Strings.create(did + CONFIG_RESOURCE), Abilities.USER_CONFIG);
		}
		return changeConfig(did, before -> config);
	}

	public static final String REQUIRED = "%s is required";

	private ACell changeConfig(AString did, java.util.function.UnaryOperator<AMap<AString, ACell>> change) {
		User user = engine.getVenueState().users().user(did);
		AMap<AString, ACell> after = (user != null) ? user.updateConfig(change) : null;
		if (after == null) throw new NotFoundException(VenueState.UNKNOWN_USER + ": " + did, did.toString());
		return Maps.of(Fields.DID, did, Fields.CONFIG, after);
	}

	/** The settings {@code value} gives, checked; null when it is absent. */
	private static AMap<AString, ACell> settings(ACell value, String field) {
		if (value == null) return null;
		AMap<AString, ACell> settings = RT.ensureMap(value);
		if (settings == null) throw new InvalidInputException(SETTINGS_NOT_A_MAP.formatted(field));
		for (var entry : settings.entrySet()) {
			AString key = RT.ensureString(entry.getKey());
			if (key == null) throw new InvalidInputException(SETTINGS_NOT_A_MAP.formatted(field));
			requireSetting(key);
			if (entry.getValue() == null) throw new InvalidInputException(NULL_SETTING.formatted(key));
			if (Fields.TIMEZONE.equals(key)) {
				String problem = covia.venue.TimeZones.problem(entry.getValue());
				if (problem != null) throw new InvalidInputException(problem);
			}
		}
		return settings;
	}

	private static void requireSetting(AString key) {
		if (!SETTINGS.contains(key.toString())) {
			throw new InvalidInputException(UNKNOWN_SETTING.formatted(key, String.join(", ", SETTINGS)));
		}
	}

	/** A user's entry; {@code withMeta} adds the venue's activity times for them, for an operator. */
	private AMap<AString, ACell> summary(User user, boolean withMeta) {
		AMap<AString, ACell> out = Maps.of(
			Fields.DID, user.getDID(),
			REGISTERED, CVMBool.TRUE,
			Fields.MANAGED, CVMBool.create(engine.managedUserName(user.getDID()) != null),
			STORAGE, storage(user));
		AMap<AString, ACell> config = user.config();
		if (!config.isEmpty()) out = out.assoc(Fields.CONFIG, config);
		ACell metadata = withMeta ? RT.getIn(user.get(), Covia.K_META) : null;
		return (metadata == null) ? out : out.assoc(Covia.K_META, metadata);
	}

	/** What a user's data takes up as stored, in bytes: their workspace and, where the dlfs adapter runs, their drives. */
	private AMap<AString, ACell> storage(User user) {
		AMap<AString, ACell> out = Maps.of(WORKSPACE, CVMLong.create(user.workspaceSize()));
		DLFSAdapter dlfs = engine.findAdapter(DLFSAdapter.class);
		return (dlfs == null) ? out : out.assoc(DRIVES, CVMLong.create(dlfs.storageSize(user.getDID())));
	}

	private AString requireDID(AString value) {
		try {
			if (value != null && DID.fromString(value.toString()) != null) return value;
		} catch (RuntimeException ignored) {
			// Converted below into a short, caller-recoverable validation error.
		}
		throw new InvalidInputException("Invalid user DID: " + value);
	}

	/** The venue resource whose authority makes a caller an operator over users. */
	private static final String USERS_RESOURCE = "users";

	/** Administrative user operations are the venue's ({@link Engine#requireVenueAuthority}). */
	private void requireVenueUserAuthority(RequestContext ctx, AString ability) {
		engine.requireVenueAuthority(ctx, USERS_RESOURCE, ability);
	}
}
