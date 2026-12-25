package covia.utils;

import java.util.Collection;
import java.util.List;

import convex.core.data.AMap;

/**
 * Where a refused setting is, for an adapter's refusal to name. A refusal says
 * which setting it is and the rule it breaks, and never repeats what was typed
 * (ADAPTERS.md, "Configuration"): a setting's own name is the adapter's, but a
 * name the operator chose, such as a bot's, and a name the adapter does not
 * know are typed, so each is given by its place among the names beside it.
 * Maps keep no order of their own, so the place is counted from 1 with the
 * names in alphabetical order, ignoring case.
 */
public final class SettingPaths {

	private SettingPaths() {}

	/** A name's place among the names beside it. */
	public static final String PLACE = "%d of %d by name";

	/** A setting that is not known: its place, then {@link NearestNames#hint}, then the names that are known. */
	public static final String UNKNOWN = "setting %s is unknown%s. Known settings: %s";

	/** The path of an entry whose name the operator chose, such as {@code adapters.slack.bots[2 of 3 by name]}. */
	public static String entry(String path, Collection<?> names, Object name) {
		return path + "[" + place(names, name) + "]";
	}

	/**
	 * Why {@code settings} is refused when it holds a setting not in
	 * {@code known}, or null when it holds none. The first by name is reported.
	 *
	 * @param path The path of {@code settings}, or empty where the caller adds it
	 */
	public static String unknown(String path, AMap<?, ?> settings, Collection<?> known) {
		List<String> knownNames = sorted(known);
		for (String name : sorted(settings.keySet())) {
			if (!knownNames.contains(name)) return unknown(path, settings, name, known);
		}
		return null;
	}

	/** Why the setting {@code name} in {@code settings} is refused, as one not in {@code known}. */
	public static String unknown(String path, AMap<?, ?> settings, Object name, Collection<?> known) {
		List<String> knownNames = sorted(known);
		String reason = UNKNOWN.formatted(place(settings.keySet(), name),
			NearestNames.hint(String.valueOf(name), knownNames), String.join(", ", knownNames));
		return path.isEmpty() ? reason : path + ": " + reason;
	}

	private static String place(Collection<?> names, Object name) {
		return PLACE.formatted(sorted(names).indexOf(String.valueOf(name)) + 1, names.size());
	}

	private static List<String> sorted(Collection<?> names) {
		return names.stream().map(String::valueOf)
			.sorted(String.CASE_INSENSITIVE_ORDER.thenComparing(String::compareTo)).toList();
	}
}
