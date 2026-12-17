package covia.adapter.kubernetes;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.lattice.CapabilityChecker;
import covia.venue.Engine;
import io.kubernetes.client.util.KubeConfig;

/**
 * One cluster the operator has declared under
 * {@code adapters.kubernetes.clusters.<name>}: how the venue connects to it,
 * who owns it, and which namespaces it may reach.
 *
 * <p>The cluster is the unit of authority. Its owner ({@code user}) and that
 * owner's agents may use it with {@code kubernetes/read} or
 * {@code kubernetes/write} on {@code <owner>/kubernetes/<cluster>[/<namespace>]};
 * anyone else needs a delegation from the owner. The venue's credentials for
 * the cluster are the ceiling: grants divide what that account may do, never
 * add to it. A spec is configuration only; {@link KubeClient} is the live
 * connection.</p>
 *
 * @param name             Config key, {@code [A-Za-z0-9_-]+}
 * @param kubeconfig       Kubeconfig file, or null when {@code inCluster}
 * @param context          Kubeconfig context to use, or null for its current context
 * @param inCluster        Connect with the venue pod's own service account
 * @param userRef          Owner: a DID, {@code u:<name>}, {@code "public"} or {@code "venue"}
 * @param namespaces       Namespaces the venue may reach on this cluster; empty for all
 * @param defaultNamespace Namespace used when a call names none
 * @param description      Human and agent-facing description, or null
 */
public record ClusterSpec(
		String name,
		Path kubeconfig,
		String context,
		boolean inCluster,
		String userRef,
		List<String> namespaces,
		String defaultNamespace,
		String description) {

	static final AString K_KUBECONFIG = Strings.intern("kubeconfig");
	static final AString K_CONTEXT = Strings.intern("context");
	static final AString K_IN_CLUSTER = Strings.intern("inCluster");
	static final AString K_USER = Strings.intern("user");
	static final AString K_NAMESPACES = Strings.intern("namespaces");
	static final AString K_DESCRIPTION = Fields.DESCRIPTION;
	private static final Set<AString> KNOWN_KEYS = Set.of(
		K_KUBECONFIG, K_CONTEXT, K_IN_CLUSTER, K_USER, K_NAMESPACES, K_DESCRIPTION);

	/** The {@code user} value naming the venue's public principal. */
	static final String PUBLIC_USER = "public";
	/** The {@code user} value naming the venue identity itself (the default). */
	static final String VENUE_USER = "venue";
	/** Namespace used when neither the call, the allow-list nor the kubeconfig names one. */
	static final String FALLBACK_NAMESPACE = "default";
	/** Where a pod finds the namespace it runs in. */
	static final Path IN_CLUSTER_NAMESPACE_FILE = Path.of("/var/run/secrets/kubernetes.io/serviceaccount/namespace");

	private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]+");
	/** A Kubernetes namespace name: an RFC 1123 DNS label. */
	static final Pattern NAMESPACE = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");

	/** Refusals of a cluster's settings; the setting's path comes first. */
	public static final String BAD_NAME = "%s: cluster name must match [A-Za-z0-9_-]+";
	public static final String NOT_OBJECT = "%s must be an object: {kubeconfig, context?, user?, namespaces?, description?} or {inCluster: true, user?, namespaces?, description?}";
	public static final String UNKNOWN_SETTING = "%s: unknown setting %s (known: kubeconfig, context, inCluster, user, namespaces, description)";
	public static final String NO_CONNECTION = "%s needs kubeconfig (the path of a kubeconfig file) or inCluster: true";
	public static final String BOTH_CONNECTIONS = "%s sets both kubeconfig and inCluster; choose one";
	public static final String CONTEXT_WITHOUT_KUBECONFIG = "%s.context applies only with kubeconfig";
	public static final String NOT_STRING = "%s.%s must be a string";
	public static final String NOT_BOOLEAN = "%s.%s must be true or false";
	public static final String BAD_PATH = "%s.kubeconfig is not a valid path: %s";
	public static final String KUBECONFIG_UNREADABLE = "%s.kubeconfig is not a readable file: %s";
	public static final String KUBECONFIG_INVALID = "%s.kubeconfig is not a valid kubeconfig file: %s";
	public static final String NO_CURRENT_CONTEXT = "%s.kubeconfig has no current-context; set %s.context";
	public static final String NO_SUCH_CONTEXT = "%s.context %s is not in the kubeconfig (contexts: %s)";
	public static final String BAD_USER = "%s.user must be a DID, u:<user> for a user of this venue, \"public\" or \"venue\": %s";
	public static final String BAD_NAMESPACES = "%s.namespaces must be a non-empty array of namespace names";
	public static final String BAD_NAMESPACE = "%s.namespaces: %s is not a valid namespace name";
	public static final String PUBLIC_DISABLED = "cluster '%s' is owned by \"public\" but public access is disabled on this venue (auth.public.enabled); name an explicit DID";

	/**
	 * Parses and checks one {@code adapters.kubernetes.clusters} entry. A
	 * kubeconfig is read now, so a missing file or context is refused at
	 * configuration; credentials are only used when the cluster is first
	 * called.
	 *
	 * @throws ConfigurationException naming the setting and what is wrong
	 */
	static ClusterSpec parse(String name, ACell cell, boolean strict) {
		String where = "adapters.kubernetes.clusters." + name;
		if (name == null || !NAME.matcher(name).matches()) throw new ConfigurationException(BAD_NAME.formatted(where));
		AMap<AString, ACell> m = RT.castMap(cell);
		if (m == null) throw new ConfigurationException(NOT_OBJECT.formatted(where));
		if (strict) {
			for (long i = 0; i < m.count(); i++) {
				ACell k = m.entryAt(i).getKey();
				if (!(k instanceof AString ks) || !KNOWN_KEYS.contains(ks)) {
					throw new ConfigurationException(UNKNOWN_SETTING.formatted(where, k));
				}
			}
		}
		String kubeconfigText = optString(m, K_KUBECONFIG, where);
		String context = optString(m, K_CONTEXT, where);
		boolean inCluster = optBoolean(m, K_IN_CLUSTER, where);
		if (kubeconfigText == null && !inCluster) throw new ConfigurationException(NO_CONNECTION.formatted(where));
		if (kubeconfigText != null && inCluster) throw new ConfigurationException(BOTH_CONNECTIONS.formatted(where));
		if (context != null && kubeconfigText == null) throw new ConfigurationException(CONTEXT_WITHOUT_KUBECONFIG.formatted(where));

		String user = optString(m, K_USER, where);
		if (user == null || user.isBlank()) user = VENUE_USER;
		if (!PUBLIC_USER.equals(user) && !VENUE_USER.equals(user) && !CapabilityChecker.namesPrincipal(user)) {
			throw new ConfigurationException(BAD_USER.formatted(where, user));
		}
		List<String> namespaces = parseNamespaces(m.get(K_NAMESPACES), where);
		String description = optString(m, K_DESCRIPTION, where);

		Path kubeconfig = null;
		String configuredNamespace;
		if (kubeconfigText != null) {
			try {
				kubeconfig = Path.of(kubeconfigText).toAbsolutePath().normalize();
			} catch (InvalidPathException e) {
				throw new ConfigurationException(BAD_PATH.formatted(where, kubeconfigText), e);
			}
			KubeConfig loaded = load(kubeconfig, where);
			if (context != null) {
				if (!loaded.setContext(context)) {
					throw new ConfigurationException(NO_SUCH_CONTEXT.formatted(where, context, contextNames(loaded)));
				}
			} else if (loaded.getCurrentContext() == null) {
				throw new ConfigurationException(NO_CURRENT_CONTEXT.formatted(where, where));
			}
			configuredNamespace = loaded.getNamespace();
		} else {
			configuredNamespace = inClusterNamespace();
		}
		String defaultNamespace = chooseDefault(configuredNamespace, namespaces);
		return new ClusterSpec(name, kubeconfig, context, inCluster, user, namespaces, defaultNamespace, description);
	}

	/** The namespace the kubeconfig or pod names, when the allow-list admits it; else the first allowed one. */
	static String chooseDefault(String configured, List<String> namespaces) {
		if (namespaces.isEmpty()) return configured != null && !configured.isBlank() ? configured : FALLBACK_NAMESPACE;
		return configured != null && namespaces.contains(configured) ? configured : namespaces.get(0);
	}

	/** Loads the kubeconfig with its own folder as the base for relative certificate paths. */
	static KubeConfig load(Path file, String where) {
		if (!Files.isReadable(file) || !Files.isRegularFile(file)) {
			throw new ConfigurationException(KUBECONFIG_UNREADABLE.formatted(where, file));
		}
		try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			KubeConfig config = KubeConfig.loadKubeConfig(reader);
			if (config == null) throw new ConfigurationException(KUBECONFIG_INVALID.formatted(where, file));
			config.setFile(file.toFile());
			return config;
		} catch (IOException e) {
			throw new ConfigurationException(KUBECONFIG_UNREADABLE.formatted(where, file), e);
		} catch (RuntimeException e) {
			// The kubeconfig parser throws for a file that is not YAML of the expected shape
			if (e instanceof ConfigurationException) throw e;
			throw new ConfigurationException(KUBECONFIG_INVALID.formatted(where, file), e);
		}
	}

	private static String inClusterNamespace() {
		try {
			if (!Files.isReadable(IN_CLUSTER_NAMESPACE_FILE)) return null;
			String ns = Files.readString(IN_CLUSTER_NAMESPACE_FILE, StandardCharsets.UTF_8).trim();
			return ns.isEmpty() ? null : ns;
		} catch (IOException e) {
			return null;
		}
	}

	private static List<String> contextNames(KubeConfig config) {
		List<String> names = new ArrayList<>();
		if (config.getContexts() != null) for (Object c : config.getContexts()) {
			if (c instanceof Map<?, ?> map && map.get("name") instanceof String n) names.add(n);
		}
		return names;
	}

	private static List<String> parseNamespaces(ACell cell, String where) {
		if (cell == null) return List.of();
		AVector<ACell> v = RT.ensureVector(cell);
		if (v == null || v.isEmpty()) throw new ConfigurationException(BAD_NAMESPACES.formatted(where));
		List<String> out = new ArrayList<>();
		for (long i = 0; i < v.count(); i++) {
			if (!(v.get(i) instanceof AString s) || !NAMESPACE.matcher(s.toString()).matches()) {
				throw new ConfigurationException(BAD_NAMESPACE.formatted(where, v.get(i)));
			}
			if (!out.contains(s.toString())) out.add(s.toString());
		}
		return List.copyOf(out);
	}

	private static String optString(AMap<AString, ACell> m, AString key, String where) {
		ACell v = m.get(key);
		if (v == null) return null;
		if (!(v instanceof AString s)) throw new ConfigurationException(NOT_STRING.formatted(where, key));
		return s.isEmpty() ? null : s.toString();
	}

	private static boolean optBoolean(AMap<AString, ACell> m, AString key, String where) {
		ACell v = m.get(key);
		if (v == null) return false;
		if (!(v instanceof CVMBool b)) throw new ConfigurationException(NOT_BOOLEAN.formatted(where, key));
		return b.booleanValue();
	}

	/**
	 * The DID that owns the cluster. {@code "public"}, {@code "venue"} and a
	 * user of this venue in short form resolve against the engine at call time.
	 *
	 * @throws ConfigurationException when the owner is {@code "public"} but the
	 *         venue has public access disabled, or a short form names no principal here
	 */
	AString userDID(Engine engine) {
		if (VENUE_USER.equals(userRef)) return engine.getDIDString();
		if (!PUBLIC_USER.equals(userRef)) {
			return engine.configuredPrincipal("cluster '" + name + "' user", Strings.create(userRef));
		}
		if (!engine.config().isPublicAccess()) throw new ConfigurationException(PUBLIC_DISABLED.formatted(name));
		return Strings.create(engine.getDIDString() + ":public");
	}

	/** Whether the allow-list admits {@code namespace}. */
	boolean allows(String namespace) {
		return namespaces.isEmpty() || namespaces.contains(namespace);
	}

	/** Whether the venue may reach cluster-wide objects here: only without an allow-list. */
	boolean reachesClusterScope() {
		return namespaces.isEmpty();
	}

	@Override
	public String toString() {
		return "ClusterSpec[" + name + (inCluster ? " in-cluster" : " " + kubeconfig) + " as " + userRef + "]";
	}
}
