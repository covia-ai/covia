package covia.venue;

import java.util.Objects;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Path;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.lattice.ALatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.DefaultCursor;
import covia.lattice.Covia;
import covia.lattice.CoviaPath;
import covia.lattice.ValuePath;

/**
 * Adapter-owned value beneath the running venue's :adapters region.
 * No user workspace, envelope or schema is imposed. Adapters may wrap this
 * component's cursor in their own domain components. Changes join the venue's
 * atomic root; external effects belong after commit. Snapshot reconciliation
 * remains a whole-venue recovery policy, not a merge of adapter operations.
 */
public final class AdapterState extends ALatticeComponent<ACell>
		implements TransactionalComponent<ACell, AdapterState> {
	private static final Pattern ADAPTER_NAME = Pattern.compile("[a-z][a-z0-9-]*");
	private final VenueContext context;
	private final String name;
	private final AString owner;
	private final ACell generation;

	AdapterState(VenueContext context, AForkableCursor<ACell> cursor, String name, AString owner, ACell generation) {
		super(cursor);
		this.context = context;
		this.name = name;
		this.owner = owner;
		this.generation = generation;
	}

	@Override public AdapterState rebind(AForkableCursor<ACell> cursor) {
		return new AdapterState(context, cursor, name, owner, generation);
	}

	static void validateName(String name) {
		if (name == null || !ADAPTER_NAME.matcher(name).matches()) {
			throw new IllegalArgumentException("Adapter name must match [a-z][a-z0-9-]*: " + name);
		}
	}

	/** The account check encloses the adapter path, so it also runs at transaction commit. */
	static AdapterState bind(VenueState venue, String name, AString owner) {
		ACell generation = owner == null ? null : RT.getIn(venue.cursor().getOrDefault(null), Covia.USER_DATA, owner, Users.GENERATION);
		return bind(venue, name, owner, generation);
	}

	/** Rebind to a venue transaction without renewing this handle's account generation. */
	public AdapterState inVenue(VenueState venue) {
		return bind(venue, name, owner, generation);
	}

	private static AdapterState bind(VenueState venue, String name, AString owner, ACell generation) {
		AForkableCursor<ACell> base = venue.cursor();
		if (owner != null) {
			base = new ATransformCursor<ACell, ACell>(base) {
				@Override protected ACell view(ACell value) {
					Users.requireCurrent(RT.getIn(value, Covia.USER_DATA, owner), generation);
					return value;
				}
				@Override protected ACell write(ACell current, ACell value) { return value; }
			};
			base.getOrDefault(null); // reject a tombstoned owner before handing out the view
		}
		AForkableCursor<ACell> state = Covia.entry(VenueState.level(base, Covia.ADAPTERS), Strings.create(name));
		return new AdapterState(venue.getContext(), state, name, owner, generation);
	}

	/**
	 * This state as it reads with {@code empty} in place of nothing stored. A
	 * transaction needs a value to start from, so an adapter gives its empty
	 * state this way to transact on state that may be new; writing back
	 * {@code empty} unchanged stores nothing.
	 */
	public AdapterState withDefault(ACell empty) {
		return rebind(DefaultCursor.create(cursor(), empty));
	}

	/** Binds an adapter's components to its checked state, including inside a draft. */
	@Override public AForkableCursor<ACell> cursor() { return super.cursor(); }

	public VenueContext getContext() { return context; }
	public String adapterName() { return name; }
	public ACell get() { return cursor().getOrDefault(null); }
	public void set(ACell value) { cursor().set(value); }
	public ACell update(UnaryOperator<ACell> action) { return cursor().updateAndGet(action); }
	public void requireCurrentUser() { cursor().getOrDefault(null); }

	/** Diagnostic location, not a caller-accessible workspace path. */
	public String rootPath() { return ":adapters/" + name; }
	public String path(String relative) {
		String r = validateRelative(relative, true);
		return r.isEmpty() ? rootPath() : rootPath() + "/" + r;
	}

	/** Optional naming convention for adapters that keep a map of user associations. */
	public String userPath(AString did, String relative) {
		if (did == null || !did.toString().startsWith("did:") || did.toString().contains("/")) {
			throw new IllegalArgumentException("Adapter state user must be a bare DID: " + did);
		}
		String suffix = validateRelative(relative, true);
		return "users/" + did + (suffix.isEmpty() ? "" : "/" + suffix);
	}

	/** Optional type-aware path access for map/vector-shaped adapter values. */
	public ACell read(String relative) {
		return ValuePath.get(get(), path(relative, true));
	}
	/** Writes {@code value} at the path, creating any missing levels above it. */
	public void write(String relative, ACell value) {
		Objects.requireNonNull(value, "Adapter state values must be non-null; use delete()");
		Path path = path(relative, false);
		update(current -> ValuePath.set(
			ValuePath.createPath((current == null) ? Maps.empty() : current, CoviaPath.parent(path), new int[1]),
			path, value));
	}
	public boolean delete(String relative) {
		Path path = path(relative, false);
		ACell previous = cursor().getAndUpdate(current -> ValuePath.remove(current, path));
		return ValuePath.contains(previous, path);
	}

	private static Path path(String path, boolean allowEmpty) {
		return CoviaPath.parse(validateRelative(path, allowEmpty));
	}
	private static String validateRelative(String relative, boolean allowEmpty) {
		if (relative == null) throw new IllegalArgumentException("Adapter state path is required");
		if (relative.isEmpty()) {
			if (allowEmpty) return relative;
			throw new IllegalArgumentException("Adapter state mutation path must not be empty");
		}
		if (relative.startsWith("/") || relative.endsWith("/") || relative.indexOf('\\') >= 0 || relative.length() > 2048) {
			throw new IllegalArgumentException("Invalid adapter state relative path: " + relative);
		}
		for (String segment : relative.split("/", -1)) {
			if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || segment.chars().anyMatch(Character::isISOControl)) {
				throw new IllegalArgumentException("Invalid adapter state path segment in: " + relative);
			}
		}
		return relative;
	}
}
