package covia.adapter.rule;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import covia.adapter.AAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnsupportedException;
import covia.grid.Principals;
import covia.lattice.Cap;
import covia.lattice.OwnedRecords;
import covia.venue.AdapterState;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Rules (RULES.md): requirements a principal places on resources of its own.
 * A rule is a capability with caveats, {@code {with, can, nb}}: whoever does
 * {@code can} to {@code with} must satisfy its caveats, whatever let the
 * request in. This adapter keeps them, as its state, and offers the
 * {@code rule:} operations; the venue asks them of every use at its
 * authorisation seam ({@link Engine#ruleDenial}).
 */
public class RuleAdapter extends AAdapter {

	/** The adapter's name. */
	public static final String NAME = "rule";

	public static final String NAME_INVALID = "name is required and must match [a-z0-9-]{1,64}";
	public static final String RULE_NOT_FOUND = "No rule named %s";
	public static final String RULE_EXISTS = "A rule named %s already exists: update or delete it";
	public static final String RULE_MALFORMED = "The rule is malformed: %s";
	public static final String CAVEAT_REQUIRED = "nb is required: a rule needs a gate or a url caveat for a use to satisfy";
	public static final String WITH_NOT_OWN = "with must name a resource of your own: %s is another principal's";
	public static final String DESCRIPTION_INVALID = "description must be a string";
	/** Refusal of a request that is not the rules' owner present in person, or that an access token carries. */
	public static final String WITH_NOT_IN_ACCOUNT = "with must name a resource in your account: %s is in none";
	public static final String COVERS_RULES = "A rule cannot cover the rules themselves (%s on x/rule): name a resource or an ability that leaves them out";
	public static final String NOT_PRESENT = "Rules are set only by the user present in person, through no access token";

	/** The key of the adapter's state the rules are under. */
	static final AString RULES = Strings.intern("rules");

	/** The resource a namespace's rules are under, {@code x/rule}; one rule is {@link #resource}. */
	public static final AString RULES_RESOURCE = Strings.intern("x/rule");

	/** What reading and setting the rules take: no rule may cover either (RULES.md, open question 4). */
	private static final List<AString> OWN_ABILITIES = List.of(Abilities.RULE_MANAGE, Capability.CRUD_READ);

	/** What a rule's record takes from an operation's input as it is given. */
	private static final AString[] CAPABILITY = {Capability.WITH, Capability.CAN, Capability.NB};

	private static final Pattern RULE_NAME = Pattern.compile("[a-z0-9-]{1,64}");

	@Override
	public String getName() {
		return NAME;
	}

	@Override
	public String getDescription() {
		return "Rules: requirements a principal places on resources of its own. Whoever does the rule's ability to its "
			+ "resource must satisfy its caveats, a gate operation or a url prefix, whatever grant let the request in.";
	}

	@Override
	protected void installAssets() {
		installAsset("rule/create", "/adapters/rule/create.json");
		installAsset("rule/update", "/adapters/rule/update.json");
		installAsset("rule/delete", "/adapters/rule/delete.json");
		installAsset("rule/list",   "/adapters/rule/list.json");
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String op = getSubOperation(meta);
		return CompletableFuture.supplyAsync(() -> switch (op) {
			case "create" -> create(ctx, input);
			case "update" -> update(ctx, input);
			case "delete" -> Maps.of(Fields.NAME, delete(ctx, requireName(input)), Fields.DELETED, CVMBool.TRUE);
			case "list" -> list(ctx);
			default -> throw new UnsupportedException("Unsupported rule operation: " + op);
		}, VIRTUAL_EXECUTOR);
	}

	// ========== The store ==========

	private OwnedRecords records() {
		return records(adapterState());
	}

	/** The rules in {@code state}, a map read as empty while nothing is stored. */
	private static OwnedRecords records(AdapterState state) {
		return new OwnedRecords(state.withDefault(Maps.empty()).cursor(), RULES);
	}

	/**
	 * The rules {@code owner} has placed on its resources, each a capability
	 * with caveats, for a use to satisfy every one that applies
	 * ({@link covia.lattice.CapabilityChecker#ruleDenial}); empty when it has
	 * none.
	 */
	public AVector<ACell> rules(AString owner) {
		AVector<ACell> rules = Vectors.empty();
		for (var entry : records().list(owner).entrySet()) rules = rules.conj(entry.getValue());
		return rules;
	}

	/**
	 * What a user sees of its rules at {@code x/rule}: each by name, as
	 * {@link #view} shows it. A snapshot, so read-only.
	 */
	@Override
	public AForkableCursor<ACell> latticeView(AString owner, RequestContext ctx) {
		if (owner == null) return null;
		AMap<AString, ACell> shown = Maps.empty();
		for (var entry : records().list(owner).entrySet()) {
			AMap<AString, ACell> record = RT.ensureMap(entry.getValue());
			if (record != null) shown = shown.assoc(entry.getKey(), view(entry.getKey(), record).dissoc(Fields.NAME));
		}
		return Cursors.create((ACell) shown);
	}

	@Override
	public void deleteUserState(AString did, AdapterState state) {
		records(state).deleteOwner(did);
	}

	/** The capability resource a rule is in its namespace: {@code x/rule/<name>}. */
	public static AString resource(AString name) {
		return Strings.create(RULES_RESOURCE + "/" + name);
	}

	// ========== Working on rules ==========

	/** Places a rule on a resource of the caller's own. */
	private AMap<AString, ACell> create(RequestContext ctx, ACell input) {
		AString owner = owner(ctx);
		AString name = requireName(input);
		requireManage(ctx, name);
		AMap<AString, ACell> record = Maps.of(
			Fields.ID, OwnedRecords.newId(),
			Fields.CREATED, engine.currentTimestamp());
		record = checked(ctx, owner, given(record, input));
		if (!records().create(owner, name, record)) throw new ConflictException(RULE_EXISTS.formatted(name));
		return view(name, record);
	}

	/** Changes a rule's resource, ability, caveats or description; what is left out stays as it is. */
	private AMap<AString, ACell> update(RequestContext ctx, ACell input) {
		AString owner = owner(ctx);
		AString name = requireName(input);
		requireManage(ctx, name);
		AMap<AString, ACell> current = RT.ensureMap(records().list(owner).get(name));
		if (current == null) throw new NotFoundException(RULE_NOT_FOUND.formatted(name), name.toString());
		checked(ctx, owner, given(current, input));
		// Each change is checked again on the record as it then stands
		AMap<AString, ACell> changed = records().update(owner, name, record -> checked(ctx, owner, given(record, input)));
		if (changed == null) throw new NotFoundException(RULE_NOT_FOUND.formatted(name), name.toString());
		return view(name, changed);
	}

	/**
	 * Removes a rule: uses of its resource need satisfy it no longer.
	 *
	 * @return its name
	 */
	private AString delete(RequestContext ctx, AString name) {
		AString owner = owner(ctx);
		requireManage(ctx, name);
		if (records().delete(owner, name) == null) throw new NotFoundException(RULE_NOT_FOUND.formatted(name), name.toString());
		return name;
	}

	/** The rules in the caller's namespace, needing {@code crud/read} on {@code x/rule}. */
	private AMap<AString, ACell> list(RequestContext ctx) {
		AString owner = owner(ctx);
		engine.requireAuthority(ctx, RULES_RESOURCE, Capability.CRUD_READ);
		AVector<ACell> items = Vectors.empty();
		for (var entry : records().list(owner).entrySet()) {
			AMap<AString, ACell> record = RT.ensureMap(entry.getValue());
			if (record != null) items = items.conj(view(entry.getKey(), record));
		}
		return Maps.of(RULES, items, Fields.TOTAL, AInteger.create(items.count()));
	}

	/**
	 * Requires that {@code ctx} may set the rule {@code name}: it holds
	 * {@code rule/manage} on it and is the rules' owner present in person,
	 * carried by no access token, so that nothing a rule binds can lift it.
	 */
	private void requireManage(RequestContext ctx, AString name) {
		engine.requireAuthority(ctx, resource(name), Abilities.RULE_MANAGE);
		if (engine.inPersonDenial(ctx) != null || !ctx.getTokens().isEmpty()) throw new AuthException(NOT_PRESENT);
	}

	// ========== What the operations take and return ==========

	/** {@code record} with the capability and description {@code input} gives; what it leaves out stays. */
	private AMap<AString, ACell> given(AMap<AString, ACell> record, ACell input) {
		AMap<AString, ACell> next = record;
		for (AString field : CAPABILITY) {
			ACell value = RT.getIn(input, field);
			if (value != null) next = next.assoc(field, value);
		}
		ACell description = RT.getIn(input, Fields.DESCRIPTION);
		if (description != null) {
			if (!(description instanceof AString)) throw new InvalidInputException(DESCRIPTION_INVALID);
			next = next.assoc(Fields.DESCRIPTION, description);
		}
		return next;
	}

	/**
	 * A rule's record as it is stored, once it is a well-formed capability
	 * with a caveat, on a resource of {@code owner}'s, whose gate, if it has
	 * one, names an operation the request can read. A principal in short form
	 * is expanded in its {@code with} and gate.
	 */
	private AMap<AString, ACell> checked(RequestContext ctx, AString owner, AMap<AString, ACell> record) {
		Cap rule = Cap.of(record);
		String invalid = rule.invalid();
		if (invalid != null) throw new InvalidInputException(RULE_MALFORMED.formatted(invalid));
		if (!rule.conditional()) throw new InvalidInputException(CAVEAT_REQUIRED);
		AMap<AString, ACell> stored = record;
		AString with = engine.expandPath(rule.with());
		AString named = null;                                   // absolute; null for every resource of the account
		if (with != null && with.count() > 0) {
			AString holder = Engine.ownerOf(with);
			if (holder != null && !owner.equals(Principals.isAgentDID(holder) ? Principals.userOf(holder) : holder)) {
				throw new InvalidInputException(WITH_NOT_OWN.formatted(holder));
			}
			named = Engine.ruleResource(with, owner);
			if (Engine.ownerOf(named) == null) throw new InvalidInputException(WITH_NOT_IN_ACCOUNT.formatted(with));
			// Kept under the one name the venue checks a use of it by, as a path in the account
			String account = owner + "/";
			if (named.toString().startsWith(account)) with = Strings.create(named.toString().substring(account.length()));
			stored = stored.assoc(Capability.WITH, with);
		}
		Cap kept = Cap.of(stored.assoc(Capability.WITH, named));
		AString rules = Engine.ruleResource(RULES_RESOURCE, owner);
		for (AString ability : OWN_ABILITIES) {
			if (kept.touches(rules, ability)) throw new InvalidInputException(COVERS_RULES.formatted(ability));
		}
		if (rule.gate() != null) {
			AString gate = engine.expandPath(rule.gate());
			engine.jobs().resolveOperation(gate, ctx);
			stored = stored.assoc(Capability.NB, rule.nb().assoc(Cap.GATE, gate));
		}
		return stored;
	}

	/** A rule's name from an operation's input. */
	private static AString requireName(ACell input) {
		AString name = RT.ensureString(RT.getIn(input, Fields.NAME));
		if (name == null || !RULE_NAME.matcher(name.toString()).matches()) throw new InvalidInputException(NAME_INVALID);
		return name;
	}

	/** What the operations and the user's view show of a rule, never its id. */
	private static AMap<AString, ACell> view(AString name, AMap<AString, ACell> record) {
		return record.dissoc(Fields.ID).assoc(Fields.NAME, name);
	}

	/** The namespace a request on rules acts in, which its rules belong to. */
	private static AString owner(RequestContext ctx) {
		AString owner = ctx.getUserDID();
		if (owner == null) throw new AuthException("Authentication required");
		return owner;
	}
}
