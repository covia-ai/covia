package covia.adapter.kubernetes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.exception.InvalidInputException;

/**
 * The kinds one cluster serves, and the forgiving lookup agents need: a kind
 * may be named as {@code Deployment}, {@code deployment}, {@code deployments},
 * {@code deploy} or {@code deployments.apps}, with or without an
 * {@code apiVersion}. A name matching nothing is refused with the nearest
 * kinds the cluster does serve.
 */
final class ResourceCatalog {

	static final AString K_RESOURCES = Strings.intern("resources");
	static final AString K_NAME = Strings.intern("name");
	static final AString K_KIND = Strings.intern("kind");
	static final AString K_NAMESPACED = Strings.intern("namespaced");
	static final AString K_SINGULAR = Strings.intern("singularName");
	static final AString K_SHORT_NAMES = Strings.intern("shortNames");
	/** The discovery name of a kind's scale subresource, after its resource name. */
	static final String SCALE_SUFFIX = "/scale";

	public static final String UNKNOWN_KIND = "Cluster '%s' serves no kind named \"%s\"%s.%s Use kubernetes:resources to list the kinds it serves.";
	public static final String KIND_REQUIRED = "kind is required: the kind of object, such as Deployment, Pod, Service or a custom resource's kind";
	public static final String BAD_API_VERSION = "apiVersion \"%s\" is not of the form v1 or <group>/<version>";

	/** An API version: a DNS label such as {@code v1} or {@code v1beta2}. */
	static final Pattern VERSION = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");
	/** An API group: a DNS subdomain such as {@code apps} or {@code cert-manager.io}. */
	static final Pattern GROUP = Pattern.compile("[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?");

	private final List<ResourceType> types;

	ResourceCatalog(List<ResourceType> types) {
		this.types = List.copyOf(types);
	}

	List<ResourceType> types() {
		return types;
	}

	/**
	 * Adds the kinds in one discovery document ({@code /api/v1} or
	 * {@code /apis/<group>/<version>}), leaving out subresources such as
	 * {@code pods/log} but noting which kinds have a {@code scale} one.
	 */
	static void addDiscovered(List<ResourceType> out, String group, String version, ACell resourceList) {
		AVector<ACell> resources = RT.ensureVector(RT.getIn(resourceList, K_RESOURCES));
		if (resources == null) return;
		Set<String> scalable = new HashSet<>();
		for (long i = 0; i < resources.count(); i++) {
			String name = str(RT.getIn(resources.get(i), K_NAME));
			if (name != null && name.endsWith(SCALE_SUFFIX)) scalable.add(name.substring(0, name.length() - SCALE_SUFFIX.length()));
		}
		for (long i = 0; i < resources.count(); i++) {
			ACell r = resources.get(i);
			String name = str(RT.getIn(r, K_NAME));
			String kind = str(RT.getIn(r, K_KIND));
			if (name == null || kind == null || name.contains("/")) continue;
			List<String> shortNames = new ArrayList<>();
			AVector<ACell> sn = RT.ensureVector(RT.getIn(r, K_SHORT_NAMES));
			if (sn != null) for (long j = 0; j < sn.count(); j++) {
				String s = str(sn.get(j));
				if (s != null) shortNames.add(s);
			}
			String singular = str(RT.getIn(r, K_SINGULAR));
			boolean namespaced = RT.getIn(r, K_NAMESPACED) instanceof CVMBool b && b.booleanValue();
			out.add(new ResourceType(group, version, kind, name, singular == null ? "" : singular,
				List.copyOf(shortNames), namespaced, scalable.contains(name)));
		}
	}

	private static String str(ACell cell) {
		return cell instanceof AString s && !s.isEmpty() ? s.toString() : null;
	}

	/**
	 * The kind {@code kindName} names, at {@code apiVersion} when given.
	 *
	 * @return the matching type, or null when nothing matches
	 * @throws InvalidInputException for a missing kind or malformed apiVersion
	 */
	ResourceType find(String kindName, String apiVersion) {
		if (kindName == null) throw new InvalidInputException(KIND_REQUIRED);
		String group = null;
		String version = null;
		if (apiVersion != null) {
			String[] parts = apiVersion.split("/", -1);
			if (parts.length == 1) {
				group = "";
				version = parts[0];
			} else if (parts.length == 2 && GROUP.matcher(parts[0]).matches()) {
				group = parts[0];
				version = parts[1];
			}
			// The version goes into request paths, so it must be a DNS label
			if (version == null || !VERSION.matcher(version).matches()) {
				throw new InvalidInputException(BAD_API_VERSION.formatted(apiVersion));
			}
		}
		String name = kindName.trim();
		// kubectl's resource.group form: deployments.apps, certificates.cert-manager.io
		if (group == null && name.contains(".")) {
			int dot = name.indexOf('.');
			ResourceType qualified = match(name.substring(0, dot), name.substring(dot + 1));
			if (qualified != null) return qualified;
		}
		ResourceType found = match(name, group);
		if (found == null) return null;
		return version == null ? found : found.atVersion(version);
	}

	/** The kind named {@code kind} in {@code group} at the version the cluster prefers, or null when it serves none. */
	ResourceType served(String kind, String group) {
		return match(kind, group);
	}

	/** The best type named {@code name} in {@code group} (any group when null): core first, then discovery order. */
	private ResourceType match(String name, String group) {
		String n = name.toLowerCase(Locale.ROOT);
		ResourceType best = null;
		for (ResourceType t : types) {
			if (group != null && !t.group().equals(group)) continue;
			boolean hit = t.kind().equalsIgnoreCase(n) || t.plural().equals(n) || t.singular().equals(n)
				|| t.shortNames().contains(n);
			if (!hit) continue;
			if (best == null || (t.group().isEmpty() && !best.group().isEmpty())) best = t;
		}
		return best;
	}

	/** The refusal for a kind nothing matches, naming the closest kinds served. */
	InvalidInputException unknown(String cluster, String kindName, String apiVersion) {
		List<String> close = closest(kindName, 3);
		String hint = close.isEmpty() ? "" : " Did you mean " + String.join(" or ", close) + "?";
		String at = apiVersion == null ? "" : " in " + apiVersion;
		return new InvalidInputException(UNKNOWN_KIND.formatted(cluster, kindName, at, hint));
	}

	/** Up to {@code max} kinds whose names are close to {@code input}, as {@code Kind (apiVersion)}. */
	List<String> closest(String input, int max) {
		String n = input.toLowerCase(Locale.ROOT);
		int cut = n.indexOf('.');
		if (cut > 0) n = n.substring(0, cut);
		record Scored(ResourceType type, int score) {}
		List<Scored> scored = new ArrayList<>();
		for (ResourceType t : types) {
			int d = Math.min(Text.distance(n, t.kind().toLowerCase(Locale.ROOT)), Text.distance(n, t.plural()));
			for (String s : t.shortNames()) d = Math.min(d, Text.distance(n, s));
			if (!t.kind().toLowerCase(Locale.ROOT).contains(n) && d > Math.max(2, n.length() / 3)) continue;
			scored.add(new Scored(t, d));
		}
		scored.sort(Comparator.comparingInt(Scored::score));
		List<String> out = new ArrayList<>();
		for (Scored s : scored) {
			String label = s.type().kind() + " (" + s.type().apiVersion() + ")";
			if (!out.contains(label)) out.add(label);
			if (out.size() == max) break;
		}
		return out;
	}
}
