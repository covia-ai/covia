package covia.adapter.kubernetes;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.exception.InvalidInputException;
import covia.utils.NearestNames;

/**
 * An operation's input as an agent sends it, read forgivingly: common
 * alternative field names are taken for the canonical ones, numbers and
 * booleans may arrive as strings, and a field the operation does not know is
 * refused with the fields it does, so a misspelt option never silently does
 * nothing.
 */
final class KubeInput {

	/** Alternative names agents use, mapped to the canonical field. */
	static final Map<String, String> ALIASES = Map.ofEntries(
		Map.entry("ns", "namespace"),
		Map.entry("all", "allNamespaces"),
		Map.entry("labels", "labelSelector"),
		Map.entry("label", "labelSelector"),
		Map.entry("selector", "labelSelector"),
		Map.entry("fields", "fieldSelector"),
		Map.entry("tailLines", "tail"),
		Map.entry("lines", "tail"),
		Map.entry("sinceSeconds", "since"),
		Map.entry("timeoutSeconds", "timeout"),
		Map.entry("until", "for"),
		Map.entry("podName", "pod"),
		Map.entry("manifests", "manifest"),
		Map.entry("yaml", "manifest"),
		Map.entry("object", "manifest"),
		Map.entry("objects", "manifest"),
		Map.entry("dry_run", "dryRun"),
		Map.entry("propagationPolicy", "propagation"),
		Map.entry("type", "kind"),
		Map.entry("resource", "kind"));

	public static final String NOT_OBJECT = "%s takes an object of fields (%s)";
	public static final String UNKNOWN_FIELD = "%s does not take '%s'%s. Fields it takes: %s";
	public static final String DUPLICATE_FIELD = "%s was given both '%s' and '%s', which mean the same; give one";
	public static final String NOT_STRING = "%s must be a string";
	public static final String NOT_BOOLEAN = "%s must be true or false";
	public static final String NOT_INTEGER = "%s must be a whole number";
	public static final String OUT_OF_RANGE = "%s must be between %d and %d";

	private final AMap<AString, ACell> fields;

	private KubeInput(AMap<AString, ACell> fields) {
		this.fields = fields;
	}

	/**
	 * Reads {@code input} for operation {@code op}, which takes the fields in
	 * {@code known} (canonical names, in the order shown to the caller).
	 */
	static KubeInput read(String op, ACell input, List<String> known) {
		if (input == null) return new KubeInput(Maps.empty());
		AMap<AString, ACell> map = RT.castMap(input);
		if (map == null) throw new InvalidInputException(NOT_OBJECT.formatted(op, String.join(", ", known)));
		Set<String> knownSet = Set.copyOf(known);
		AMap<AString, ACell> out = Maps.empty();
		for (long i = 0; i < map.count(); i++) {
			var e = map.entryAt(i);
			String key = String.valueOf(e.getKey());
			String canonical = knownSet.contains(key) ? key : ALIASES.get(key);
			if (canonical == null || !knownSet.contains(canonical)) {
				throw new InvalidInputException(UNKNOWN_FIELD.formatted(op, key,
					NearestNames.hint(key, known), String.join(", ", known)));
			}
			AString ck = Strings.create(canonical);
			if (out.containsKey(ck)) {
				String other = original(map, canonical, key);
				String first = other.compareTo(key) <= 0 ? other : key;
				String second = first.equals(other) ? key : other;
				throw new InvalidInputException(DUPLICATE_FIELD.formatted(op, first, second));
			}
			if (e.getValue() != null) out = out.assoc(ck, e.getValue());
		}
		return new KubeInput(out);
	}

	/** The name the caller used for a field already read as {@code canonical}. */
	private static String original(AMap<AString, ACell> map, String canonical, String other) {
		for (long i = 0; i < map.count(); i++) {
			String key = String.valueOf(map.entryAt(i).getKey());
			if (!key.equals(other) && (key.equals(canonical) || canonical.equals(ALIASES.get(key)))) return key;
		}
		return canonical;
	}

	boolean has(String key) {
		return fields.containsKey(Strings.create(key));
	}

	ACell raw(String key) {
		return fields.get(Strings.create(key));
	}

	/** An optional string; a number is taken as its text. Blank is absent. */
	String string(String key) {
		ACell v = raw(key);
		if (v == null) return null;
		String s;
		if (v instanceof AString text) s = text.toString();
		else if (v instanceof CVMLong || v instanceof CVMDouble) s = v.toString();
		else throw new InvalidInputException(NOT_STRING.formatted(key));
		s = s.trim();
		return s.isEmpty() ? null : s;
	}

	/** An optional boolean; {@code "true"} and {@code "false"} are taken too. */
	Boolean bool(String key) {
		ACell v = raw(key);
		if (v == null) return null;
		if (v instanceof CVMBool b) return b.booleanValue();
		if (v instanceof AString s) {
			String t = s.toString().trim().toLowerCase(Locale.ROOT);
			if (t.equals("true") || t.equals("yes")) return true;
			if (t.equals("false") || t.equals("no")) return false;
		}
		throw new InvalidInputException(NOT_BOOLEAN.formatted(key));
	}

	boolean flag(String key) {
		Boolean b = bool(key);
		return b != null && b;
	}

	/** Whether the call asks for every namespace: by flag, or by naming {@code all} or {@code *}. */
	boolean everyNamespace() {
		String ns = string("namespace");
		return flag("allNamespaces") || "*".equals(ns) || "all".equalsIgnoreCase(ns);
	}

	private static final Pattern DURATION = Pattern.compile("(\\d{1,9})\\s*([smhd]?)");

	/** An optional length of time, as a number of seconds or a duration such as {@code 10m}, within bounds; else refused with {@code refusal}. */
	Long seconds(String key, String refusal, long min, long max) {
		ACell v = raw(key);
		if (v == null) return null;
		String text = v instanceof CVMLong || v instanceof AString ? v.toString().trim().toLowerCase(Locale.ROOT) : "";
		Matcher m = DURATION.matcher(text);
		if (!m.matches()) throw new InvalidInputException(refusal);
		long seconds = Long.parseLong(m.group(1)) * switch (m.group(2)) {
			case "m" -> 60;
			case "h" -> 3600;
			case "d" -> 86400;
			default -> 1;
		};
		if (seconds < min || seconds > max) throw new InvalidInputException(refusal);
		return seconds;
	}

	/** An optional whole number within bounds; numeric text is taken too. */
	Integer integer(String key, int min, int max) {
		ACell v = raw(key);
		if (v == null) return null;
		long n;
		if (v instanceof CVMLong l) n = l.longValue();
		else if (v instanceof CVMDouble d && d.doubleValue() == Math.rint(d.doubleValue())) n = (long) d.doubleValue();
		else if (v instanceof AString s && s.toString().trim().matches("-?\\d{1,18}")) n = Long.parseLong(s.toString().trim());
		else throw new InvalidInputException(NOT_INTEGER.formatted(key));
		if (n < min || n > max) throw new InvalidInputException(OUT_OF_RANGE.formatted(key, min, max));
		return (int) n;
	}
}
