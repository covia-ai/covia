package covia.adapter.rule;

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
 * request in, but the owner acting directly. This adapter keeps them, as its state, and offers the
 * {@code rule:} operations; the venue asks them of every use at its
 * authorisation seam ({@link Engine#ruleDenial}).
 */
public class RuleAdapter extends AAdapter {

	/** The adapter's name. */
	public static final String NAME = "rule";

	/** The owner gate (RULES.md, Standard gates), as a rule or capability names it. */
	public static final AString OWNER_GATE = Strings.intern("v/ops/rule/gates/owner");

	public static final String NAME_INVALID = "name is required and must match [a-z0-9-]{1,64}";
	public static final String RULE_NOT_FOUND = "No rule named %s";
	public static final String RULE_EXISTS = "A rule named %s already exists: update or delete it";
	public static final String RULE_MALFORMED = "The rule is malformed: %s";
	public static final String CAVEAT_REQUIRED = "nb is required: a rule needs a gate or a url caveat for a use to satisfy";
	public static final String WITH_NOT_OWN = "with must name a resource of your own: %s is another principal's";
	public static final String WITH_NOT_IN_ACCOUNT = "with must name a resource in your account: %s is in none";
	public static final String DESCRIPTION_INVALID = "description must be a string";
	/** Refusal to delete a rule every account starts with, which the account has not changed. */
	public static final String STARTING_RULE = "%s is a rule every account starts with: update it to change what it lets through";
	/** Refusal to move a rule every account starts with to another resource or ability. */
	public static final String STARTING_RULE_GUARDS = "%s is a rule every account starts with: its with and can stay as they are, and nb changes what it lets through";

	public static final String NOT_THE_OWNER = "Only %s in person may do this, or a caller this gate lists";
	public static final String NOT_DIRECT = "Only %s in person may do this, through no access token or callable, or a caller this gate lists";
	public static final String PRESENT_INVALID = "present must be \"person\" or \"direct\"";
	public static final String NO_RESOURCE = "This gate rules on a use of a resource: its input names none of an account's";

	/** The owner gate's setting for what counts as the owner in person. */
	static final AString PRESENT = Strings.intern("present");
	/** {@link #PRESENT}: the owner, as the request first authenticated; the gate's default. */
	static final AString PERSON = Strings.intern("person");
	/** {@link #PRESENT}: the owner acting directly, through no access token or callable and under no caps. */
	static final AString DIRECT = Strings.intern("direct");

	/** The key of the adapter's state the rules are under. */
	static final AString RULES = Strings.intern("rules");

	/** The resource a namespace's rules are under, {@code x/rule}; one rule is {@link #resource}. */
	public static final AString RULES_RESOURCE = Strings.intern("x/rule");

	/** What a rule's record takes from an operation's input as it is given. */
	private static final AString[] CAPABILITY = {Capability.WITH, Capability.CAN, Capability.NB};
	/** What a rule guards: the fields no change to a rule every account starts with may move. */
	private static final AString[] GUARD = {Capability.WITH, Capability.CAN};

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
		installAsset("rule/gates/owner", "/adapters/rule/gates-owner.json");
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String op = getSubOperation(meta);
		return CompletableFuture.supplyAsync(() -> switch (op) {
			case "create" -> create(ctx, input);
			case "update" -> update(ctx, input);
			case "delete" -> Maps.of(Fields.NAME, delete(ctx, requireName(input)), Fields.DELETED, CVMBool.TRUE);
			case "list" -> list(ctx);
			case "gates/owner" -> ownerGate(input);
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
	 * The rules {@code owner} holds, by name, each a capability with caveats:
	 * those it has placed on its resources, and any rule every account
	 * starts with as it has changed it. Empty when it holds none. The rules
	 * that bind a use are these with the starting rules it has not changed
	 * ({@link Engine#rulesOf}).
	 */
	public AMap<AString, ACell> stored(AString owner) {
		return records().list(owner);
	}

	/** As {@link #stored(AString)}, read from the rule adapter's {@code state} itself, whatever state the adapter is in. */
	public static AMap<AString, ACell> stored(AdapterState state, AString owner) {
		return records(state).list(owner);
	}

	/** The name of the rule on changing an account's rules, which every account starts with. */
	public static final AString RULES_RULE = Strings.intern("rules");

	/**
	 * Changing an account's rules is the owner's alone to start with: the
	 * owner acting directly, whom no rule binds, and nobody else until the
	 * owner lists them here.
	 */
	@Override
	public AMap<AString, ACell> startingRules() {
		return Maps.of(RULES_RULE, Maps.of(
			Capability.WITH, RULES_RESOURCE,
			Capability.CAN, Abilities.RULE_MANAGE,
			Capability.NB, Maps.of(Cap.GATE, OWNER_GATE, Cap.ARGS, Maps.of(PRESENT, DIRECT)),
			Fields.DESCRIPTION, Strings.create("Guards changes to this account's rules. It starts as the owner alone, "
				+ "acting directly; a principal listed in callers may change them too.")));
	}

	/** Every rule that binds {@code owner}'s account, by name: its own, and the starting rules it has not changed, each marked {@code starting}. */
	private AMap<AString, ACell> shown(AString owner) {
		AMap<AString, ACell> stored = stored(owner);
		AMap<AString, ACell> shown = Maps.empty();
		for (var starting : engine.startingRules().entrySet()) {
			AMap<AString, ACell> rule = RT.ensureMap(starting.getValue());
			if (rule != null && !stored.containsKey(starting.getKey())) {
				shown = shown.assoc(starting.getKey(), view(starting.getKey(), rule).assoc(STARTING, CVMBool.TRUE));
			}
		}
		for (var entry : stored.entrySet()) {
			AMap<AString, ACell> record = RT.ensureMap(Engine.asStarted(engine.startingRules().get(entry.getKey()), entry.getValue()));
			if (record != null) shown = shown.assoc(entry.getKey(), view(entry.getKey(), record));
		}
		return shown;
	}

	/** On a rule as shown: true for one every account starts with that this account has not changed. */
	static final AString STARTING = Strings.intern("starting");

	/**
	 * What a user sees of its rules at {@code x/rule}: each by name, as
	 * {@link #view} shows it. A snapshot, so read-only.
	 */
	@Override
	public AForkableCursor<ACell> latticeView(AString owner, RequestContext ctx) {
		if (owner == null) return null;
		AMap<AString, ACell> shown = Maps.empty();
		for (var entry : shown(owner).entrySet()) {
			shown = shown.assoc(entry.getKey(), RT.ensureMap(entry.getValue()).dissoc(Fields.NAME));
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
		if (engine.startingRules().containsKey(name) || !records().create(owner, name, record)) {
			throw new ConflictException(RULE_EXISTS.formatted(name));
		}
		return view(name, record);
	}

	/** Changes a rule's resource, ability, caveats or description; what is left out stays as it is. */
	private AMap<AString, ACell> update(RequestContext ctx, ACell input) {
		AString owner = owner(ctx);
		AString name = requireName(input);
		requireManage(ctx, name);
		AMap<AString, ACell> starting = RT.ensureMap(engine.startingRules().get(name));
		if (starting != null) requireSameGuard(name, starting, input);
		AMap<AString, ACell> current = RT.ensureMap(records().list(owner).get(name));
		if (current == null) {
			// A rule every account starts with is held by the account from its first change
			if (starting == null) throw new NotFoundException(RULE_NOT_FOUND.formatted(name), name.toString());
			AMap<AString, ACell> first = checked(ctx, owner, given(starting.assoc(Fields.ID, OwnedRecords.newId())
				.assoc(Fields.CREATED, engine.currentTimestamp()), input));
			if (records().create(owner, name, first)) return view(name, first);
			current = RT.ensureMap(records().list(owner).get(name));
		}
		checked(ctx, owner, given(current, input));
		// Each change is checked again on the record as it then stands
		AMap<AString, ACell> changed = records().update(owner, name,
			record -> checked(ctx, owner, given(RT.ensureMap(Engine.asStarted(starting, record)), input)));
		if (changed == null) throw new NotFoundException(RULE_NOT_FOUND.formatted(name), name.toString());
		return view(name, changed);
	}

	/** Refuses a change that would move the rule {@code starting}, which every account starts with, to another resource or ability. */
	private static void requireSameGuard(AString name, AMap<AString, ACell> starting, ACell input) {
		for (AString field : GUARD) {
			ACell value = RT.getIn(input, field);
			if (value != null && !value.equals(starting.get(field))) throw new InvalidInputException(STARTING_RULE_GUARDS.formatted(name));
		}
	}

	/**
	 * Removes a rule: uses of its resource need satisfy it no longer.
	 *
	 * @return its name
	 */
	private AString delete(RequestContext ctx, AString name) {
		AString owner = owner(ctx);
		requireManage(ctx, name);
		if (records().delete(owner, name) == null) {
			if (engine.startingRules().containsKey(name)) throw new InvalidInputException(STARTING_RULE.formatted(name));
			throw new NotFoundException(RULE_NOT_FOUND.formatted(name), name.toString());
		}
		return name;
	}

	/** The rules in the caller's namespace, needing {@code crud/read} on {@code x/rule}. */
	private AMap<AString, ACell> list(RequestContext ctx) {
		AString owner = owner(ctx);
		engine.requireAuthority(ctx, RULES_RESOURCE, Capability.CRUD_READ);
		AVector<ACell> items = Vectors.empty();
		for (var entry : shown(owner).entrySet()) items = items.conj(entry.getValue());
		return Maps.of(RULES, items, Fields.TOTAL, AInteger.create(items.count()));
	}

	/**
	 * Requires that {@code ctx} may set the rule {@code name}: it holds
	 * {@code rule/manage} on it and satisfies the rule on an account's rules,
	 * which starts as the owner acting directly alone
	 * ({@link #startingRules}), so that nothing a rule binds can lift it
	 * until the owner says it may. The owner acting directly is bound by none
	 * of their rules ({@link Engine#actsDirectlyAs}), so can always read and
	 * change one.
	 */
	private void requireManage(RequestContext ctx, AString name) {
		engine.requireAuthority(ctx, resource(name), Abilities.RULE_MANAGE);
	}

	// ========== Standard gates ==========

	/**
	 * The owner gate (RULES.md, Standard gates): passes the owner of the
	 * resource being used when present in person, and a caller acting for a
	 * principal its {@code callers} lists ({@link Engine#actsFor}). The owner is
	 * the account of the gate input's {@code with}, and is present when it is
	 * the request's {@code authority} and the venue tells the request is
	 * {@code inPerson}; with {@code present: "direct"}, when it tells it is
	 * {@code direct}. Everything it reads is what the venue tells a gate
	 * ({@link Engine#requestFacts}), so it and the venue's own checks answer
	 * alike.
	 */
	private ACell ownerGate(ACell input) {
		AString holder = Engine.ownerOf(RT.ensureString(RT.getIn(input, Capability.WITH)));
		if (holder == null) throw new InvalidInputException(NO_RESOURCE);
		AString owner = account(holder);
		ACell present = RT.getIn(input, PRESENT);
		if (present != null && !PERSON.equals(present) && !DIRECT.equals(present)) throw new InvalidInputException(PRESENT_INVALID);
		boolean direct = DIRECT.equals(present);
		ACell request = RT.getIn(input, Fields.REQUEST);
		if (owner.equals(RT.getIn(request, Fields.AUTHORITY))
				&& CVMBool.TRUE.equals(RT.getIn(request, direct ? Fields.DIRECT : Fields.IN_PERSON))) return CVMBool.TRUE;
		AString caller = RT.ensureString(RT.getIn(input, Fields.CALLER));
		AVector<ACell> callers = RT.ensureVector(RT.getIn(input, Fields.CALLERS));
		if (caller != null && callers != null) {
			for (ACell listed : callers) {
				if (engine.actsFor(caller, engine.expandPrincipal(RT.ensureString(listed)))) return CVMBool.TRUE;
			}
		}
		throw new AuthException((direct ? NOT_DIRECT : NOT_THE_OWNER).formatted(owner));
	}

	/** The account {@code holder} is in: a user's own, an agent's owner's. */
	private static AString account(AString holder) {
		return Principals.isAgentDID(holder) ? Principals.userOf(holder) : holder;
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
		if (with != null && with.count() > 0) {
			AString holder = Engine.ownerOf(with);
			if (holder != null && !owner.equals(account(holder))) {
				throw new InvalidInputException(WITH_NOT_OWN.formatted(holder));
			}
			// Kept under the one name the venue checks a use of it by, as a path in the account
			String named = Engine.ruleResource(with, owner).toString();
			if (!named.startsWith("did:")) throw new InvalidInputException(WITH_NOT_IN_ACCOUNT.formatted(with));
			String account = owner + "/";
			if (named.startsWith(account)) with = Strings.create(named.substring(account.length()));
			stored = stored.assoc(Capability.WITH, with);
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
