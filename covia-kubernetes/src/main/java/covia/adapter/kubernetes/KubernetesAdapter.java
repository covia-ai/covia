package covia.adapter.kubernetes;

import static covia.adapter.kubernetes.KubeObject.cells;
import static covia.adapter.kubernetes.KubeObject.name;
import static covia.adapter.kubernetes.KubeObject.num;
import static covia.adapter.kubernetes.KubeObject.str;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.ConflictException;
import covia.exception.CoviaException;
import covia.exception.ForbiddenException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.NotFoundException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.utils.NearestNames;
import covia.utils.SettingPaths;
import covia.venue.Engine;
import covia.venue.RequestContext;
import io.kubernetes.client.openapi.Pair;

/**
 * Kubernetes adapter: lets agents inspect and manage workloads on clusters
 * the venue operator has declared ({@code adapters.kubernetes.clusters}).
 *
 * <p>The operations are built for agents rather than as a full API: kinds
 * may be named as kubectl names them, a single cluster need not be named,
 * lists come back as kubectl's compact table, objects come back without the
 * server's bookkeeping and with Secret values hidden, and a failure says what
 * was attempted, why it failed in the venue's words, and then what the
 * cluster said.</p>
 *
 * <p>Authority: {@code kubernetes/read} or {@code kubernetes/write} on
 * {@code <owner>/kubernetes/<cluster>/<namespace>} for objects in a
 * namespace and {@code <owner>/kubernetes/<cluster>} for cluster-wide ones
 * (which also covers every namespace), plus the caller's outbound HTTP
 * authority for the cluster's API server on each request. A cluster's
 * {@code namespaces} allow-list bounds every caller. See {@link ClusterSpec}.</p>
 */
public class KubernetesAdapter extends AAdapter implements AutoCloseable {

	public static final String NAME = "kubernetes";

	/** Read objects, lists, kinds and logs, and wait on objects. */
	public static final AString ABILITY_READ = Strings.intern("kubernetes/read");
	/** Apply, delete, scale and restart objects, and write Secrets. */
	public static final AString ABILITY_WRITE = Strings.intern("kubernetes/write");

	static final AString K_CLUSTERS = Strings.intern("clusters");
	private static final AString K_ENABLED = Strings.intern("enabled");
	private static final Set<AString> KNOWN_KEYS = Set.of(K_CLUSTERS, K_ENABLED);

	/** Refusals of the {@code adapters.kubernetes} settings. */
	public static final String CLUSTERS_NOT_OBJECT = "adapters.kubernetes.clusters must be an object of cluster name -> settings";

	/** Refusals of a call. */
	public static final String NO_CLUSTERS = "This venue has no Kubernetes clusters configured (adapters.kubernetes.clusters)";
	public static final String CLUSTER_REQUIRED = "cluster is required: you may use several clusters here (%s)";
	public static final String NO_CLUSTER_KNOWN = "You may use none of this venue's Kubernetes clusters as a whole. If you may use a namespace of one, name it in namespace";
	public static final String UNKNOWN_CLUSTER = "This venue has no Kubernetes cluster named '%s' that you may use (%s)";
	public static final String NAMESPACE_OUT_OF_REACH = "Cluster '%s' is limited to namespaces %s, so namespace \"%s\" is out of reach";
	public static final String CLUSTER_SCOPE_OUT_OF_REACH = "Cluster '%s' is limited to namespaces %s, so cluster-wide objects such as %s are out of reach";
	public static final String BAD_NAMESPACE = "namespace \"%s\" is not a valid namespace name (lowercase letters, digits and '-', at most 63)";
	public static final String BAD_NAME = "\"%s\" is not a valid Kubernetes object name";
	public static final String NAME_REQUIRED = "name is required: the name of the %s to %s. To see the %s there, use kubernetes:list";
	public static final String KIND_TWICE = "kind is \"%s\" but name \"%s\" names another kind; give the kind once";
	public static final String POD_REQUIRED = "pod is required: a pod's name, or a workload as kind/name such as deployment/web";
	public static final String NO_SELECTOR = "%s has no label selector to find its pods by; name a pod instead";
	public static final String NO_PODS = "%s has no pods (selector %s)";
	public static final String BAD_SINCE = "since must be a duration such as 30s, 10m, 2h or 1d, or a number of seconds";
	public static final String CONTINUE_ONE = "continue goes on with a list of one namespace or of the whole cluster, and this one reads namespaces %s one by one: name one of them";
	public static final String BAD_PROPAGATION = "propagation must be background, foreground or orphan";
	public static final String SECRET_NAME_REQUIRED = "name is required: the name of the Secret to create or update";
	public static final String SECRET_EMPTY = "give at least one of generate, values or from: the keys to set in the Secret";
	public static final String NOT_KEY_MAP = "%s must be an object of Secret key -> %s";
	public static final String BAD_KEY = "\"%s\" is not a valid Secret key (letters, digits, '-', '_' and '.')";
	public static final String KEY_TWICE = "key \"%s\" is given in more than one of generate, values and from";
	public static final String UNKNOWN_GENERATOR = "generate.%s: no kind of value \"%s\"%s. Kinds: %s";
	public static final String BAD_ROTATE = "rotate must be true or a list of keys named in generate";
	public static final String ROTATE_NOT_GENERATED = "rotate names \"%s\", which generate does not; only generated keys are rotated";
	public static final String FROM_NOT_REF = "from.%s must name one of your secrets as s/NAME";
	public static final String FROM_OWN_ONLY = "from.%s names %s, which is not in your own secret store; a value put in a Secret can be read back from the cluster, so only your own secrets are taken";
	public static final String FROM_MISSING = "from.%s names %s, but your secret store has no such secret";
	public static final String TYPE_FIXED = "%s is of type %s, and a Secret's type cannot change (asked for %s)";
	public static final String APPLIED_BEFORE = " Applied before the failure: %s.";
	public static final String NOT_ATTEMPTED = " Not attempted: %s.";
	public static final String REPLICAS_REQUIRED = "replicas is required: how many pods %s should run";
	public static final String NOT_SCALABLE = "%s cannot be scaled: cluster '%s' serves no scale subresource for %s. Kinds that scale there: %s";
	public static final String NOT_RESTARTABLE = "%s cannot be restarted: restart replaces the pods of a Deployment, StatefulSet or DaemonSet. To replace one pod, delete it and its controller makes another";
	public static final String BAD_TIMEOUT = "timeout must be a duration such as 30s, 5m or 1h, or a number of seconds, at most 1h; 0 looks once without waiting";
	public static final String GAVE_UP = "Gave up after %s waiting for %s to be %s: %s.";
	public static final String NOT_YET = "%s is not %s: %s.";
	public static final String WILL_NOT_BE = "%s will not be %s: %s.";
	public static final String GONE_WHILE_WAITING = "%s was deleted while waiting for it to be %s";
	public static final String PODS_NOT_READY = " Pods not ready: %s.";

	/** Notes in results. */
	public static final String NOTE_EMPTY = "No %s.";
	public static final String NOTE_MORE = "More items exist: call again with continue set to this result's continue value.";
	public static final String NOTE_MORE_IN = "More items exist in namespaces %s: list each of them by itself to read the rest.";
	public static final String NOTE_NO_CLUSTERS = "You may not use any of this venue's Kubernetes clusters.";
	public static final String NOTE_ABSENT = "%s was not there, so there was nothing to delete.";
	public static final String NOTE_DELETING = "Kubernetes accepted the deletion; dependent objects and finalizers may take a moment to finish.";
	public static final String NOTE_DRY_RUN = "Dry run: the cluster checked the request and changed nothing.";
	public static final String NOTE_EMPTY_LOG = "The container has written nothing%s.";
	public static final String NOTE_TRUNCATED = "The log was cut at %d bytes; use tail or since to read less.";
	public static final String NOTE_CHOSEN_POD = "Read pod %s of %s; its other pods are in otherPods.";
	public static final String NOTE_SCALED = "Pods start or stop in the background; use kubernetes:wait to wait until it is ready.";
	public static final String NOTE_SCALE_UNCHANGED = "It already had %d replicas, so nothing was changed.";
	public static final String NOTE_RESTARTED = "Its pods are replaced in the background, as its update strategy says; use kubernetes:wait to wait until it is ready.";
	public static final String NOTE_PAUSED = "The Deployment is paused, so its pods are replaced only once it is resumed (spec.paused: false).";

	static final int DEFAULT_LIST_LIMIT = 100;
	static final int MAX_LIST_LIMIT = 500;
	static final int DEFAULT_TAIL = 200;
	static final int MAX_TAIL = 10_000;
	static final int LOG_LIMIT_BYTES = 256 * 1024;
	static final int MAX_REPLICAS = 100_000;
	/** Inside an agent's default tool-call limit (five minutes), so a default wait answers within the call. */
	static final long DEFAULT_WAIT_SECONDS = 240;
	static final long MAX_WAIT_SECONDS = 3600;
	/** How far back health looks for restarts and Warning events by default: the cluster's default event lifetime. */
	static final long DEFAULT_SINCE_SECONDS = 3600;

	static final List<String> RESOURCES_FIELDS = List.of("cluster", "filter", "refresh");
	static final List<String> GET_FIELDS = List.of("cluster", "kind", "name", "namespace", "apiVersion");
	static final List<String> LIST_FIELDS = List.of("cluster", "kind", "namespace", "allNamespaces",
		"labelSelector", "fieldSelector", "limit", "continue", "full", "apiVersion");
	private static final List<String> LOGS_FIELDS = List.of("cluster", "pod", "kind", "name", "namespace",
		"container", "tail", "since", "previous", "timestamps");
	private static final List<String> APPLY_FIELDS = List.of("cluster", "manifest", "namespace", "dryRun", "force");
	private static final List<String> DELETE_FIELDS = List.of("cluster", "kind", "name", "namespace", "apiVersion",
		"propagation", "dryRun");
	static final List<String> SECRET_FIELDS = List.of("cluster", "name", "namespace", "type", "generate", "values",
		"from", "rotate");
	static final List<String> SCALE_FIELDS = List.of("cluster", "kind", "name", "namespace", "apiVersion", "replicas");
	static final List<String> RESTART_FIELDS = List.of("cluster", "kind", "name", "namespace");
	static final List<String> WAIT_FIELDS = List.of("cluster", "kind", "name", "namespace", "apiVersion", "for", "timeout");
	static final List<String> OVERVIEW_FIELDS = List.of("cluster", "namespace", "allNamespaces");
	static final List<String> HEALTH_FIELDS = List.of("cluster", "namespace", "allNamespaces", "since");
	/** Kinds {@code restart} replaces the pods of, all in the {@code apps} group. */
	private static final Set<String> RESTARTABLE = Set.of("Deployment", "StatefulSet", "DaemonSet");

	/** Kinds whose pods {@code logs} finds through {@code spec.selector}. */
	private static final Set<String> SELECTOR_KINDS = Set.of("Deployment", "StatefulSet", "DaemonSet", "ReplicaSet",
		"Job", "ReplicationController", "Service");

	/** The skill family under {@code v/skills/kubernetes}: the entry skill first, which opens the rest. */
	static final List<String> SKILLS = List.of("kubernetes", "kubernetes-deploy", "kubernetes-troubleshoot", "kubernetes-monitoring",
		"kubernetes-operations", "kubernetes-secrets", "kubernetes-networking", "kubernetes-venue");
	static final String SKILLSET = "kubernetes";
	private static final String SKILL_RESOURCES = "/adapters/kubernetes/skills/";

	private volatile Map<String, KubeClient> clusters = Map.of();

	@Override
	public String getName() {
		return NAME;
	}

	@Override
	public String getDescription() {
		return "Inspects and manages workloads on the Kubernetes clusters the venue operator has declared: "
			+ "discover kinds, get and list objects, read pod logs, apply manifests, delete objects, "
			+ "scale and restart workloads, wait until they are ready, and survey a cluster for what it runs and what is wrong.";
	}

	@Override
	protected void installAssets() {
		for (String op : List.of("clusters", "resources", "get", "list", "logs", "apply", "delete", "secret",
				"scale", "restart", "wait", "overview", "health")) {
			installAsset("kubernetes/" + op, "/adapters/kubernetes/" + op + ".json");
		}
		// The entry skill is installed at its family path and the root/ mirror from the same
		// resource, so both hold one asset and general agents see one index line (SKILLS.md)
		installSkill("root/" + SKILLS.get(0), SKILL_RESOURCES + SKILLS.get(0) + ".json");
		for (String skill : SKILLS) {
			installSkill(SKILLSET + "/" + skill, SKILL_RESOURCES + skill + ".json");
		}
	}

	// ------------------------------------------------------------ configuration

	@Override
	public void configure(AMap<AString, ACell> config, boolean strict) {
		if (config == null) config = Maps.empty();
		if (strict) {
			String unknown = SettingPaths.unknown("adapters.kubernetes", config, KNOWN_KEYS);
			if (unknown != null) throw new ConfigurationException(unknown);
		}
		AMap<AString, ACell> declared = Maps.empty();
		ACell cell = config.get(K_CLUSTERS);
		if (cell != null) {
			declared = RT.castMap(cell);
			if (declared == null) throw new ConfigurationException(CLUSTERS_NOT_OBJECT);
		}
		List<ClusterSpec> specs = new ArrayList<>();
		for (long i = 0; i < declared.count(); i++) {
			var e = declared.entryAt(i);
			String at = SettingPaths.entry("adapters.kubernetes.clusters", declared.keySet(), e.getKey());
			specs.add(ClusterSpec.parse(at, String.valueOf(e.getKey()), e.getValue(), strict));
		}
		Map<String, KubeClient> previous = clusters;
		// By name, so listings and messages read the same every time
		Map<String, KubeClient> next = new TreeMap<>();
		for (ClusterSpec spec : specs) {
			KubeClient existing = previous.get(spec.name());
			next.put(spec.name(), existing != null && existing.spec.equals(spec) ? existing : new KubeClient(spec, () -> engine));
		}
		clusters = Collections.unmodifiableMap(next);
		for (KubeClient old : previous.values()) {
			if (next.get(old.spec.name()) != old) old.close();
		}
	}

	@Override
	public void close() {
		for (KubeClient c : clusters.values()) c.close();
	}

	// ------------------------------------------------------------ dispatch

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String op = getSubOperation(meta);
		if ("wait".equals(op)) {
			// Cancelling the job cancels this future, which ends the watch
			CompletableFuture<ACell> waiting = new CompletableFuture<>();
			return waiting.completeAsync(() -> waitUntil(ctx, input, waiting), VIRTUAL_EXECUTOR);
		}
		Function<ACell, ACell> work = switch (op == null ? "" : op) {
			case "clusters" -> in -> clusters(ctx, in);
			case "resources" -> in -> resources(ctx, in);
			case "get" -> in -> get(ctx, in);
			case "list" -> in -> list(ctx, in);
			case "logs" -> in -> logs(ctx, in);
			case "apply" -> in -> apply(ctx, in);
			case "delete" -> in -> delete(ctx, in);
			case "secret" -> in -> secret(ctx, in);
			case "scale" -> in -> scale(ctx, in);
			case "restart" -> in -> restart(ctx, in);
			case "overview" -> in -> overview(ctx, in);
			case "health" -> in -> health(ctx, in);
			default -> throw new UnsupportedException("Unsupported Kubernetes operation: " + op);
		};
		return CompletableFuture.supplyAsync(() -> work.apply(input), VIRTUAL_EXECUTOR);
	}

	// ------------------------------------------------------------ authority

	private AString resource(ClusterSpec spec, String namespace) {
		String base = spec.userDID(engine) + "/kubernetes/" + spec.name();
		return Strings.create(namespace == null ? base : base + "/" + namespace);
	}

	private void require(RequestContext ctx, KubeClient c, String namespace, AString ability) {
		engine.requireLocalAccess(ctx, resource(c.spec, namespace), ability);
	}

	private boolean may(RequestContext ctx, KubeClient c, String namespace, AString ability) {
		try {
			require(ctx, c, namespace, ability);
			return true;
		} catch (AuthException e) {
			return false;
		}
	}

	/**
	 * Whether the caller holds either ability on the cluster, or in a namespace
	 * it is known to mean: one of {@code named}, the default or an allow-listed
	 * one. A grant on any other namespace is seen only by a call that names it.
	 */
	private boolean mayUse(RequestContext ctx, KubeClient c, List<String> named) {
		List<String> scopes = new ArrayList<>();
		scopes.add(null);
		scopes.add(c.spec.defaultNamespace());
		scopes.addAll(c.spec.namespaces());
		for (String ns : named) if (ClusterSpec.NAMESPACE.matcher(ns).matches()) scopes.add(ns);
		for (String ns : scopes) {
			if (may(ctx, c, ns, ABILITY_READ) || may(ctx, c, ns, ABILITY_WRITE)) return true;
		}
		return false;
	}

	/** The cluster a call names, or the one it may mean when it names none, once the caller may use it. */
	private KubeClient cluster(RequestContext ctx, KubeInput in) {
		String ns = in.string("namespace");
		return cluster(ctx, in, ns == null ? List.of() : List.of(ns));
	}

	/**
	 * As above, for a call that acts in {@code namespaces}. A caller with no
	 * grant there is refused before anything is sent, discovery included.
	 */
	private KubeClient cluster(RequestContext ctx, KubeInput in, List<String> namespaces) {
		String name = in.string("cluster");
		Map<String, KubeClient> all = clusters;
		if (all.isEmpty()) throw new UnsupportedException(NO_CLUSTERS);
		KubeClient meant = name != null ? all.get(name) : all.size() == 1 ? all.values().iterator().next() : null;
		if (meant != null) {
			if (!mayUse(ctx, meant, namespaces)) {
				// The refusal names the namespace asked for: a grant there is the least that would do
				String asked = namespaces.isEmpty() ? null : namespaces.get(0);
				if (asked != null) checkNamespace(asked);
				require(ctx, meant, asked, ABILITY_READ);
			}
			return meant;
		}
		List<String> usable = new ArrayList<>();
		for (KubeClient c : all.values()) if (mayUse(ctx, c, namespaces)) usable.add(c.spec.name());
		String choices = usable.isEmpty() ? "none you may use" : String.join(", ", usable);
		if (name != null) throw new InvalidInputException(UNKNOWN_CLUSTER.formatted(name, choices));
		if (usable.isEmpty()) throw new ForbiddenException(NO_CLUSTER_KNOWN);
		if (usable.size() == 1) return all.get(usable.get(0));
		throw new InvalidInputException(CLUSTER_REQUIRED.formatted(choices));
	}

	/**
	 * The namespace a call on {@code type} acts in (null for a cluster-wide
	 * kind), once the caller's authority and the cluster's allow-list admit it.
	 */
	private String target(RequestContext ctx, KubeClient c, ResourceType type, String requested, AString ability) {
		if (!type.namespaced()) {
			require(ctx, c, null, ability);
			if (!c.spec.reachesClusterScope()) {
				throw new ForbiddenException(CLUSTER_SCOPE_OUT_OF_REACH.formatted(c.spec.name(), c.spec.namespaces(), type.kind()));
			}
			return null;
		}
		return admit(ctx, c, requested != null ? requested : c.spec.defaultNamespace(), ability);
	}

	/** {@code ns}, once the caller's authority and the cluster's allow-list admit it. */
	private String admit(RequestContext ctx, KubeClient c, String ns, AString ability) {
		checkNamespace(ns);
		require(ctx, c, ns, ability);
		if (!c.spec.allows(ns)) {
			throw new ForbiddenException(NAMESPACE_OUT_OF_REACH.formatted(c.spec.name(), c.spec.namespaces(), ns));
		}
		return ns;
	}

	/** Why the caller may not read the whole cluster at once, or null when it may. */
	private String clusterRefusal(RequestContext ctx, KubeClient c) {
		if (!c.spec.reachesClusterScope()) return Survey.CLUSTER_LIMITED.formatted(c.spec.name(), c.spec.namespaces());
		return may(ctx, c, null, ABILITY_READ) ? null : Survey.NO_CLUSTER_GRANT.formatted(c.spec.name());
	}

	/** Every namespace the caller may read: all at once when that is the whole cluster, else each in turn. */
	private Scope everyNamespace(RequestContext ctx, KubeClient c) {
		String refusal = clusterRefusal(ctx, c);
		if (refusal == null) return Scope.cluster();
		List<String> candidates = c.spec.reachesClusterScope() ? clusterNamespaces(ctx, c) : c.spec.namespaces();
		List<String> readable = candidates.stream().filter(ns -> may(ctx, c, ns, ABILITY_READ)).toList();
		if (readable.isEmpty()) require(ctx, c, null, ABILITY_READ);
		return Scope.namespaces(readable, refusal);
	}

	/**
	 * The names of the cluster's namespaces, read with the venue's account to
	 * find those a caller may read; the default namespace alone when the
	 * cluster does not let the venue list them.
	 */
	private static List<String> clusterNamespaces(RequestContext ctx, KubeClient c) {
		try {
			return c.listAll(ctx, c.resolve(ctx, "Namespace", "v1"), null, null, Survey.METADATA_TYPE, Survey.MAX_OBJECTS)
				.stream().map(KubeObject::name).toList();
		} catch (ForbiddenException refused) {
			return List.of(c.spec.defaultNamespace());
		}
	}

	static void checkNamespace(String ns) {
		if (!ClusterSpec.NAMESPACE.matcher(ns).matches()) throw new InvalidInputException(BAD_NAMESPACE.formatted(ns));
	}

	/** Characters an object name may have here: those Kubernetes names use, nothing that could change a URL path. */
	private static final Pattern OBJECT_NAME = Pattern.compile("[A-Za-z0-9._:-]{1,253}");

	static void checkName(String name) {
		if (name.equals(".") || name.equals("..") || !OBJECT_NAME.matcher(name).matches()) {
			throw new InvalidInputException(BAD_NAME.formatted(name));
		}
	}

	/** A kind and name, where the name may carry the kind as {@code kind/name}. */
	record Named(String kind, String name) {
		static Named of(String kind, String name) {
			if (name == null || !name.contains("/")) return new Named(kind, name);
			int slash = name.indexOf('/');
			String k = name.substring(0, slash);
			String n = name.substring(slash + 1);
			if (kind != null && !kind.equalsIgnoreCase(k)) throw new InvalidInputException(KIND_TWICE.formatted(kind, name));
			return new Named(kind != null ? kind : k, n.isEmpty() ? null : n);
		}
	}

	/** The one object a call acts on, in {@code namespace} unless it is cluster-wide. */
	private record Subject(KubeClient cluster, ResourceType type, String namespace, String name) {

		String path() {
			return type.objectPath(namespace, name);
		}

		String described() {
			return Text.object(type.kind(), name, namespace);
		}

		/** The object as a result names it. */
		AMap<AString, ACell> entry() {
			AMap<AString, ACell> m = Maps.of(KubeFields.KIND, Strings.create(type.kind()), KubeFields.NAME, Strings.create(name));
			return namespace == null ? m : m.assoc(KubeFields.NAMESPACE, Strings.create(namespace));
		}

		/** The start of a result about the object alone. */
		AMap<AString, ACell> result() {
			return entry().assoc(KubeFields.CLUSTER, Strings.create(cluster.spec.name()));
		}
	}

	/** The object a call names by {@code kind} and {@code name}, to {@code verb} it, once the caller may. */
	private Subject subject(RequestContext ctx, KubeInput in, String verb, AString ability) {
		KubeClient c = cluster(ctx, in);
		Named named = Named.of(in.string("kind"), in.string("name"));
		ResourceType type = c.resolve(ctx, named.kind(), in.string("apiVersion"));
		String ns = target(ctx, c, type, in.string("namespace"), ability);
		if (named.name() == null) throw new InvalidInputException(NAME_REQUIRED.formatted(type.kind(), verb, type.plural()));
		checkName(named.name());
		return new Subject(c, type, ns, named.name());
	}

	// ------------------------------------------------------------ operations

	ACell clusters(RequestContext ctx, ACell input) {
		KubeInput.read("kubernetes:clusters", input, List.of());
		AVector<ACell> out = Vectors.empty();
		for (KubeClient c : clusters.values()) {
			if (!mayUse(ctx, c, List.of())) continue;
			ClusterSpec s = c.spec;
			AMap<AString, ACell> entry = Maps.of(
				KubeFields.NAME, Strings.create(s.name()),
				KubeFields.DEFAULT_NAMESPACE, Strings.create(s.defaultNamespace()),
				KubeFields.NAMESPACES, s.namespaces().isEmpty() ? KubeFields.ALL : cells(s.namespaces()));
			if (s.description() != null) entry = entry.assoc(KubeFields.DESCRIPTION, Strings.create(s.description()));
			try {
				String version = c.version(ctx);
				entry = entry.assoc(KubeFields.REACHABLE, CVMBool.TRUE).assoc(KubeFields.SERVER, Strings.create(c.serverOrigin()));
				if (version != null) entry = entry.assoc(KubeFields.VERSION, Strings.create(version));
			} catch (CoviaException e) {
				entry = entry.assoc(KubeFields.REACHABLE, CVMBool.FALSE).assoc(KubeFields.ERROR, Strings.create(e.getMessage()));
			}
			out = out.conj(entry);
		}
		AMap<AString, ACell> result = Maps.of(KubeFields.CLUSTERS, out);
		if (out.isEmpty()) result = result.assoc(KubeFields.NOTE, Strings.create(clusters.isEmpty() ? NO_CLUSTERS : NOTE_NO_CLUSTERS));
		return result;
	}

	ACell resources(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:resources", input, RESOURCES_FIELDS);
		KubeClient c = cluster(ctx, in);
		String filter = in.string("filter");
		String f = filter == null ? null : filter.toLowerCase(Locale.ROOT);
		AVector<ACell> rows = Vectors.empty();
		for (ResourceType t : c.catalog(ctx, in.flag("refresh")).types()) {
			if (f != null && !(t.kind().toLowerCase(Locale.ROOT).contains(f) || t.plural().contains(f)
					|| t.group().contains(f) || t.shortNames().contains(f))) continue;
			AMap<AString, ACell> row = Maps.of(
				KubeFields.KIND, Strings.create(t.kind()),
				KubeFields.API_VERSION, Strings.create(t.apiVersion()),
				KubeFields.NAME, Strings.create(t.plural()),
				KubeFields.NAMESPACED, CVMBool.create(t.namespaced()));
			if (!t.shortNames().isEmpty()) row = row.assoc(KubeFields.SHORT_NAMES, cells(t.shortNames()));
			rows = rows.conj(row);
		}
		return Maps.of(KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.COUNT, CVMLong.create(rows.count()), KubeFields.RESOURCES, rows);
	}

	ACell get(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:get", input, GET_FIELDS);
		Subject s = subject(ctx, in, "read", ABILITY_READ);
		ACell object = s.cluster().getJson(ctx, s.path(), null, null, "get " + s.described());
		AMap<AString, ACell> map = RT.castMap(object);
		return map == null ? object : Views.clean(map);
	}

	ACell list(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:list", input, LIST_FIELDS);
		KubeClient c = cluster(ctx, in);
		ResourceType type = c.resolve(ctx, in.string("kind"), in.string("apiVersion"));
		boolean full = in.flag("full");
		Integer limit = in.integer("limit", 1, MAX_LIST_LIMIT);
		List<Pair> query = KubeClient.query(
			"labelSelector", in.string("labelSelector"),
			"fieldSelector", in.string("fieldSelector"),
			"limit", Integer.toString(limit == null ? DEFAULT_LIST_LIMIT : limit),
			"continue", in.string("continue"));

		AMap<AString, ACell> result = Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.KIND, Strings.create(type.kind()),
			KubeFields.API_VERSION, Strings.create(type.apiVersion()));
		Scope scope;
		if (!type.namespaced()) {
			target(ctx, c, type, null, ABILITY_READ);
			scope = Scope.cluster();
		} else {
			scope = in.everyNamespace() ? everyNamespace(ctx, c)
				: Scope.namespace(target(ctx, c, type, in.string("namespace"), ABILITY_READ), null);
			result = scope.addTo(result);
		}
		List<String> namespaces = scope.namespaces();
		boolean several = namespaces.size() > 1;
		if (several && in.has("continue")) throw new InvalidInputException(CONTINUE_ONE.formatted(namespaces));
		boolean spanning = several || (type.namespaced() && scope.wholeCluster());

		List<Supplier<ACell>> reads = new ArrayList<>();
		for (String ns : namespaces) {
			reads.add(() -> c.getJson(ctx, type.collectionPath(ns), query, full ? null : KubeClient.TABLE_TYPE, "list " + type.allIn(ns)));
		}
		List<ACell> pages = Reads.all(reads);

		AVector<ACell> items = Vectors.empty();
		Views.Table table = null;
		String next = null;
		List<String> cut = new ArrayList<>();
		for (int i = 0; i < pages.size(); i++) {
			ACell page = pages.get(i);
			if (full) {
				for (ACell cell : KubeObject.list(page, "items")) {
					AMap<AString, ACell> item = RT.castMap(cell);
					if (item == null) continue;
					// List items carry no kind or apiVersion of their own
					items = items.conj(Views.clean(item.assoc(KubeFields.API_VERSION, Strings.create(type.apiVersion()))
						.assoc(KubeFields.KIND, Strings.create(type.kind()))));
				}
			} else {
				Views.Table t = "Table".equals(str(page, "kind")) ? Views.table(page, spanning) : Views.fromList(page, spanning);
				table = table == null ? t : table.plus(t);
			}
			next = str(page, "metadata", "continue");
			if (next != null) cut.add(namespaces.get(i));
		}
		long count = full ? items.count() : table.rows().count();
		result = result.assoc(KubeFields.COUNT, CVMLong.create(count));
		result = full ? result.assoc(KubeFields.ITEMS, items)
			: result.assoc(KubeFields.COLUMNS, table.columns()).assoc(KubeFields.ROWS, table.rows());
		if (several && !cut.isEmpty()) {
			return result.assoc(KubeFields.NOTE, Strings.create(NOTE_MORE_IN.formatted(String.join(", ", cut))));
		}
		if (next != null) return result.assoc(KubeFields.CONTINUE, Strings.create(next)).assoc(KubeFields.NOTE, Strings.create(NOTE_MORE));
		if (count > 0) return result;
		return result.assoc(KubeFields.NOTE, Strings.create(NOTE_EMPTY.formatted(
			several ? type.plural() + " in namespaces " + String.join(", ", namespaces) : type.allIn(namespaces.get(0)))));
	}

	ACell logs(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:logs", input, LOGS_FIELDS);
		KubeClient c = cluster(ctx, in);
		String podIn = in.string("pod");
		Named named = podIn != null ? Named.of(in.string("kind"), podIn) : Named.of(in.string("kind"), in.string("name"));
		if (named.name() == null) throw new InvalidInputException(POD_REQUIRED);
		checkName(named.name());
		ResourceType podType = c.resolve(ctx, "Pod", "v1");
		String ns = target(ctx, c, podType, in.string("namespace"), ABILITY_READ);

		String pod = named.name();
		AVector<ACell> others = Vectors.empty();
		String workload = null;
		if (named.kind() != null) {
			ResourceType type = c.resolve(ctx, named.kind(), null);
			if (!type.kind().equals("Pod")) {
				workload = Text.object(type.kind(), named.name(), ns);
				List<String> pods = podsOf(ctx, c, type, ns, named.name(), workload);
				pod = pods.get(0);
				for (int i = 1; i < pods.size(); i++) others = others.conj(Strings.create(pods.get(i)));
			}
		}
		Integer tailIn = in.integer("tail", 1, MAX_TAIL);
		int tail = tailIn == null ? DEFAULT_TAIL : tailIn;
		String container = in.string("container");
		boolean previous = in.flag("previous");
		Long since = in.seconds("since", BAD_SINCE, 1, Long.MAX_VALUE);
		List<Pair> query = KubeClient.query(
			"container", container,
			"tailLines", Integer.toString(tail),
			"sinceSeconds", since == null ? null : since.toString(),
			"previous", previous ? "true" : null,
			"timestamps", in.flag("timestamps") ? "true" : null,
			"limitBytes", Integer.toString(LOG_LIMIT_BYTES));
		String action = "read the logs of " + Text.object("pod", pod, ns);
		KubeClient.Answer answer = c.send(ctx, "GET", "/api/v1/namespaces/" + ns + "/pods/" + pod + "/log",
			query, null, null, KubeClient.ANY_TYPE, action);
		byte[] bytes = answer.body() == null ? new byte[0] : answer.body();
		String log = new String(bytes, StandardCharsets.UTF_8);
		long lines = log.isEmpty() ? 0 : log.lines().count();

		AMap<AString, ACell> result = Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.NAMESPACE, Strings.create(ns),
			KubeFields.POD, Strings.create(pod),
			KubeFields.LINES, CVMLong.create(lines),
			KubeFields.LOG, Strings.create(log));
		if (container != null) result = result.assoc(KubeFields.CONTAINER, Strings.create(container));
		List<String> notes = new ArrayList<>();
		if (bytes.length >= LOG_LIMIT_BYTES) {
			result = result.assoc(KubeFields.TRUNCATED, CVMBool.TRUE);
			notes.add(NOTE_TRUNCATED.formatted(LOG_LIMIT_BYTES));
		}
		if (log.isEmpty()) notes.add(NOTE_EMPTY_LOG.formatted(
			(previous ? " in its previous run" : "") + (since != null ? " in that time" : "")));
		if (!others.isEmpty()) {
			result = result.assoc(KubeFields.OTHER_PODS, others);
			notes.add(NOTE_CHOSEN_POD.formatted(pod, workload));
		}
		if (!notes.isEmpty()) result = result.assoc(KubeFields.NOTE, Strings.create(String.join(" ", notes)));
		return result;
	}

	/** The pods a workload selects, the one to read first: running and ready, newest first. */
	private List<String> podsOf(RequestContext ctx, KubeClient c, ResourceType type, String ns, String name, String described) {
		if (!type.namespaced() || !SELECTOR_KINDS.contains(type.kind())) {
			throw new InvalidInputException(NO_SELECTOR.formatted(described));
		}
		ACell object = c.getJson(ctx, type.objectPath(ns, name), null, null, "get " + described);
		String selector = LabelSelector.of(type, object);
		if (selector == null) throw new InvalidInputException(NO_SELECTOR.formatted(described));
		record Candidate(String name, boolean ready, String created) {}
		List<Candidate> candidates = new ArrayList<>();
		for (ACell p : podsMatching(ctx, c, ns, selector, described)) {
			String created = str(p, "metadata", "creationTimestamp");
			candidates.add(new Candidate(name(p), Readiness.podProblem(p) == null, created == null ? "" : created));
		}
		if (candidates.isEmpty()) throw new NotFoundException(NO_PODS.formatted(described, selector), described);
		candidates.sort(Comparator.comparing(Candidate::ready).thenComparing(Candidate::created).reversed());
		return candidates.stream().map(Candidate::name).toList();
	}

	/** The pods in {@code ns} that {@code selector} matches, as full objects. */
	private static AVector<ACell> podsMatching(RequestContext ctx, KubeClient c, String ns, String selector, String described) {
		return KubeObject.list(c.getJson(ctx, "/api/v1/namespaces/" + ns + "/pods", KubeClient.query("labelSelector", selector),
			null, "list the pods of " + described), "items");
	}

	ACell apply(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:apply", input, APPLY_FIELDS);
		List<AMap<AString, ACell>> objects = Manifests.read(in.raw("manifest"));
		String namespaceIn = in.string("namespace");
		List<String> namespaces = new ArrayList<>(objects.stream().map(KubeObject::namespace).filter(Objects::nonNull).toList());
		if (namespaceIn != null) namespaces.add(namespaceIn);
		KubeClient c = cluster(ctx, in, namespaces);
		boolean dryRun = in.flag("dryRun");
		boolean force = in.flag("force");

		// Everything is resolved and authorised before anything is sent
		record Planned(Subject subject, AMap<AString, ACell> body) {}
		List<Planned> plan = new ArrayList<>();
		for (AMap<AString, ACell> o : objects) {
			ResourceType type = c.resolve(ctx, Manifests.kindOf(o), str(o, "apiVersion"));
			checkName(name(o));
			String own = KubeObject.namespace(o);
			String ns = target(ctx, c, type, own != null ? own : namespaceIn, ABILITY_WRITE);
			plan.add(new Planned(new Subject(c, type, ns, name(o)), Manifests.forApply(o, ns)));
		}

		List<Pair> query = KubeClient.query(
			"fieldManager", KubeClient.FIELD_MANAGER,
			"force", force ? "true" : null,
			"dryRun", dryRun ? "All" : null);
		AVector<ACell> applied = Vectors.empty();
		List<String> done = new ArrayList<>();
		for (int i = 0; i < plan.size(); i++) {
			Subject s = plan.get(i).subject();
			KubeClient.Answer answer;
			try {
				answer = c.send(ctx, "PATCH", s.path(), query, json(plan.get(i).body()), KubeClient.APPLY_TYPE, KubeClient.JSON_TYPE,
					"apply " + s.described(), KubeClient.APPLY_CONFLICT_HINT);
			} catch (RuntimeException e) {
				if (done.isEmpty()) throw e;
				List<String> rest = plan.subList(i + 1, plan.size()).stream().map(p -> p.subject().described()).toList();
				throw withContext(e, APPLIED_BEFORE.formatted(String.join(", ", done))
					+ (rest.isEmpty() ? "" : NOT_ATTEMPTED.formatted(String.join(", ", rest))));
			}
			String outcome = answer.status() == 201 ? "created" : "configured";
			applied = applied.conj(s.entry().assoc(KubeFields.RESULT, Strings.create(dryRun ? outcome + " (dry run)" : outcome)));
			done.add(s.described());
			// The kinds a definition adds are served from now on, so an object of one can be applied next
			if (!dryRun && s.type().kind().equals("CustomResourceDefinition")) c.forgetCatalog();
		}
		AMap<AString, ACell> result = Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.APPLIED, applied);
		if (dryRun) result = result.assoc(KubeFields.DRY_RUN, CVMBool.TRUE).assoc(KubeFields.NOTE, Strings.create(NOTE_DRY_RUN));
		return result;
	}

	private static byte[] json(ACell body) {
		return JSON.toString(body).getBytes(StandardCharsets.UTF_8);
	}

	/** {@code e} with {@code context} added to its message, as the same kind of failure. */
	static RuntimeException withContext(RuntimeException e, String context) {
		String m = e.getMessage() + context;
		if (e instanceof InvalidInputException) return new InvalidInputException(m, e);
		if (e instanceof ForbiddenException) return new ForbiddenException(m, e);
		if (e instanceof NotFoundException nf) return new NotFoundException(m, nf.getRef());
		if (e instanceof ConflictException) return new ConflictException(m);
		if (e instanceof UnavailableException) return new UnavailableException(m, e);
		if (e instanceof ConfigurationException) return new ConfigurationException(m, e);
		if (e instanceof UnsupportedException) return new UnsupportedException(m);
		if (e instanceof ResponseException) return new ResponseException(m, e);
		return e;
	}

	ACell delete(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:delete", input, DELETE_FIELDS);
		Subject s = subject(ctx, in, "delete", ABILITY_WRITE);
		String propagation = propagation(in.string("propagation"));
		boolean dryRun = in.flag("dryRun");
		try {
			s.cluster().send(ctx, "DELETE", s.path(),
				KubeClient.query("propagationPolicy", propagation, "dryRun", dryRun ? "All" : null),
				null, null, KubeClient.JSON_TYPE, "delete " + s.described());
		} catch (NotFoundException absent) {
			return s.result().assoc(KubeFields.DELETED, CVMBool.FALSE)
				.assoc(KubeFields.NOTE, Strings.create(NOTE_ABSENT.formatted(s.described())));
		}
		return s.result().assoc(KubeFields.DELETED, CVMBool.create(!dryRun))
			.assoc(KubeFields.NOTE, Strings.create(dryRun ? NOTE_DRY_RUN : NOTE_DELETING));
	}

	/**
	 * Sets how many replicas a workload runs, through its {@code scale}
	 * subresource as {@code kubectl scale} does: an update recorded under its
	 * own field manager, so the count never becomes part of what {@code apply}
	 * owns. Nothing is written when the count is already right.
	 */
	ACell scale(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:scale", input, SCALE_FIELDS);
		Subject s = subject(ctx, in, "scale", ABILITY_WRITE);
		KubeClient c = s.cluster();
		Integer replicas = in.integer("replicas", 0, MAX_REPLICAS);
		if (replicas == null) throw new InvalidInputException(REPLICAS_REQUIRED.formatted(s.described()));
		if (!s.type().scalable()) {
			Set<String> kinds = new TreeSet<>();
			for (ResourceType t : c.catalog(ctx, false).types()) if (t.scalable()) kinds.add(t.kind());
			throw new InvalidInputException(NOT_SCALABLE.formatted(s.described(), c.spec.name(), s.type().plural(),
				kinds.isEmpty() ? "none" : String.join(", ", kinds)));
		}
		String path = s.path() + "/scale";
		long previous = num(c.getJson(ctx, path, null, null, "get " + s.described()), 0, "spec", "replicas");
		AMap<AString, ACell> result = s.result()
			.assoc(KubeFields.REPLICAS, CVMLong.create(replicas))
			.assoc(KubeFields.PREVIOUS, CVMLong.create(previous));
		if (previous == replicas) {
			return result.assoc(KubeFields.RESULT, Strings.create("unchanged"))
				.assoc(KubeFields.NOTE, Strings.create(NOTE_SCALE_UNCHANGED.formatted(replicas)));
		}
		c.send(ctx, "PATCH", path, KubeClient.query("fieldManager", KubeClient.SCALE_FIELD_MANAGER),
			json(Maps.of(KubeFields.SPEC, Maps.of(KubeFields.REPLICAS, CVMLong.create(replicas)))),
			KubeClient.MERGE_PATCH_TYPE, KubeClient.JSON_TYPE, "scale " + s.described());
		return result.assoc(KubeFields.RESULT, Strings.create("scaled")).assoc(KubeFields.NOTE, Strings.create(NOTE_SCALED));
	}

	/**
	 * Replaces a workload's pods, as {@code kubectl rollout restart} does: its
	 * pod template is stamped with the time, under its own field manager, and
	 * the controller rolls the pods out again by its update strategy.
	 */
	ACell restart(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:restart", input, RESTART_FIELDS);
		Subject s = subject(ctx, in, "restart", ABILITY_WRITE);
		if (!s.type().group().equals("apps") || !RESTARTABLE.contains(s.type().kind())) {
			throw new InvalidInputException(NOT_RESTARTABLE.formatted(s.described()));
		}
		AString at = Strings.create(Instant.ofEpochMilli(engine.currentTimestamp().longValue()).toString());
		AMap<AString, ACell> patch = Maps.of(KubeFields.SPEC, Maps.of(KubeFields.TEMPLATE, Maps.of(KubeFields.METADATA,
			Maps.of(KubeFields.ANNOTATIONS, Maps.of(KubeFields.RESTARTED_AT_ANNOTATION, at)))));
		String action = "restart " + s.described();
		ACell restarted = s.cluster().json(s.cluster().send(ctx, "PATCH", s.path(),
			KubeClient.query("fieldManager", KubeClient.RESTART_FIELD_MANAGER),
			json(patch), KubeClient.MERGE_PATCH_TYPE, KubeClient.JSON_TYPE, action), action);
		return s.result().assoc(KubeFields.RESTARTED_AT, at).assoc(KubeFields.NOTE,
			Strings.create(KubeObject.isTrue(restarted, "spec", "paused") ? NOTE_PAUSED : NOTE_RESTARTED));
	}

	/**
	 * Waits until an object is ready, deleted or has a condition, by watching
	 * it, as {@code kubectl rollout status} and {@code kubectl wait} do. The
	 * job runs until then, or until the timeout, when it fails saying where the
	 * object stands and, for a workload, which of its pods are not ready and
	 * why. A state that will not change by itself, such as a rollout past its
	 * progress deadline or a failed Job, fails at once.
	 *
	 * @param ended Completed, or cancelled, when nobody waits any longer: the watch then stops
	 */
	ACell waitUntil(RequestContext ctx, ACell input, CompletableFuture<?> ended) {
		KubeInput in = KubeInput.read("kubernetes:wait", input, WAIT_FIELDS);
		Subject s = subject(ctx, in, "wait for", ABILITY_READ);
		KubeClient c = s.cluster();
		Readiness.Goal goal = Readiness.Goal.parse(in.string("for"));
		long timeout = timeout(in);
		String described = s.described();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);

		// Where the object stands, updated by each event of the watch
		final class Watched {
			ACell object;
			String version;
			Readiness.Verdict verdict;
			boolean expired;

			void see(ACell o) {
				object = o;
				if (o != null) version = str(o, "metadata", "resourceVersion");
				verdict = Readiness.judge(goal, s.type(), o);
			}
		}
		Watched w = new Watched();
		w.see(look(ctx, s, goal));
		String action = "watch " + described;
		while (w.verdict.state() == Readiness.State.WAITING) {
			long remaining = deadline - System.nanoTime();
			if (remaining <= 0) break;
			long round = Math.max(1, Math.min(KubeClient.WATCH_ROUND_SECONDS, TimeUnit.NANOSECONDS.toSeconds(remaining) + 1));
			List<Pair> query = KubeClient.query(
				"watch", "true",
				"fieldSelector", "metadata.name=" + s.name(),
				"resourceVersion", w.version,
				"allowWatchBookmarks", "true",
				"timeoutSeconds", Long.toString(round));
			w.expired = false;
			c.watch(ctx, s.type().collectionPath(s.namespace()), query, action, ended, event -> {
				String kind = str(event, "type");
				ACell object = RT.getIn(event, KubeFields.OBJECT);
				switch (kind == null ? "" : kind) {
					case "ADDED", "MODIFIED" -> w.see(object);
					case "DELETED" -> {
						if (goal.kind() != Readiness.Kind.DELETED) {
							throw new NotFoundException(GONE_WHILE_WAITING.formatted(described, goal.describe()), described);
						}
						w.see(null);
					}
					case "BOOKMARK" -> {
						String version = str(object, "metadata", "resourceVersion");
						if (version != null) w.version = version;
					}
					case "ERROR" -> {
						// 410 Gone: the version watched from is too old to resume from, so look again
						long code = num(object, 0, "code");
						if (code == 410) {
							w.expired = true;
							return true;
						}
						throw c.failure((int) code, JSON.toString(object), action, null);
					}
					default -> { }
				}
				return w.verdict.state() != Readiness.State.WAITING;
			});
			if (w.expired) w.see(look(ctx, s, goal));
		}

		Readiness.Verdict v = w.verdict;
		if (v.state() == Readiness.State.MET) {
			return s.result()
				.assoc(KubeFields.FOR, Strings.create(goal.describe()))
				.assoc(KubeFields.MET, CVMBool.TRUE)
				.assoc(KubeFields.STATE, Strings.create(v.detail()));
		}
		String pods = goal.kind() == Readiness.Kind.DELETED ? "" : podsNotReady(ctx, s, w.object);
		if (v.state() == Readiness.State.FAILED) {
			throw new InvalidStateException(WILL_NOT_BE.formatted(described, goal.describe(), v.detail()) + pods);
		}
		if (timeout == 0) throw new UnavailableException(NOT_YET.formatted(described, goal.describe(), v.detail()) + pods);
		throw new UnavailableException(GAVE_UP.formatted(Text.duration(timeout), described, goal.describe(), v.detail()) + pods);
	}

	/** A wait's {@code timeout} in seconds: {@link #DEFAULT_WAIT_SECONDS} when absent, zero to look once. */
	static long timeout(KubeInput in) {
		Long seconds = in.seconds("timeout", BAD_TIMEOUT, 0, MAX_WAIT_SECONDS);
		return seconds == null ? DEFAULT_WAIT_SECONDS : seconds;
	}

	/** The object as it is, or null when it is not there and that is what a wait for deletion wants. */
	private static ACell look(RequestContext ctx, Subject s, Readiness.Goal goal) {
		try {
			return s.cluster().getJson(ctx, s.path(), null, null, "get " + s.described());
		} catch (NotFoundException absent) {
			if (goal.kind() == Readiness.Kind.DELETED) return null;
			throw absent;
		}
	}

	/**
	 * {@code " Pods not ready: …."} naming up to a few of a workload's pods that
	 * are not running and ready, and why; empty for a kind with no pods of its
	 * own or when none is found. Describing the pods is an aid to the wait's
	 * own answer, so a failure to list them leaves it out.
	 */
	private static String podsNotReady(RequestContext ctx, Subject s, ACell object) {
		if (object == null || !s.type().namespaced() || !SELECTOR_KINDS.contains(s.type().kind())) return "";
		String selector = LabelSelector.of(s.type(), object);
		if (selector == null) return "";
		List<String> notReady = new ArrayList<>();
		try {
			for (ACell pod : podsMatching(ctx, s.cluster(), s.namespace(), selector, s.described())) {
				String problem = Readiness.podProblem(pod);
				if (problem != null) notReady.add(Health.describe(pod, problem));
			}
		} catch (CoviaException e) {
			return "";
		}
		return notReady.isEmpty() ? "" : PODS_NOT_READY.formatted(String.join("; ", Health.shown(notReady)));
	}

	/** A survey of where a call asks, and what is wrong in it: what overview and health both describe. */
	private record Review(KubeClient cluster, ResourceCatalog catalog, Survey survey, Health.Report report) {}

	/** Surveys the namespace asked for, else everything the caller may read, and judges it. */
	private Review review(RequestContext ctx, KubeInput in) {
		KubeClient c = cluster(ctx, in);
		Long since = in.seconds("since", BAD_SINCE, 1, Long.MAX_VALUE);
		String ns = in.string("namespace");
		Scope scope = ns == null || in.everyNamespace() ? everyNamespace(ctx, c)
			: Scope.namespace(admit(ctx, c, ns, ABILITY_READ), clusterRefusal(ctx, c));
		ResourceCatalog catalog = c.catalog(ctx, false);
		Survey survey = Survey.read(ctx, c, catalog, scope);
		return new Review(c, catalog, survey,
			Health.judge(survey, engine.currentTimestamp().longValue(), since == null ? DEFAULT_SINCE_SECONDS : since));
	}

	/**
	 * What a cluster looks like to the caller: its nodes, what each namespace
	 * runs, the API groups installed beyond Kubernetes' own, which tools write
	 * its workloads, its storage classes and how many problems it has.
	 */
	ACell overview(RequestContext ctx, ACell input) {
		Review r = review(ctx, KubeInput.read("kubernetes:overview", input, OVERVIEW_FIELDS));
		AMap<AString, ACell> result = Overview.render(r.survey(), r.report(), r.catalog())
			.assoc(KubeFields.CLUSTER, Strings.create(r.cluster().spec.name()))
			.assoc(KubeFields.SERVER, Strings.create(r.cluster().serverOrigin()));
		// The namespaces read are the rows of the overview's namespace table, so the scope adds only the rest
		Scope scope = r.survey().scope();
		if (scope.wholeCluster()) result = result.assoc(KubeFields.ALL_NAMESPACES, CVMBool.TRUE);
		if (scope.named()) result = result.assoc(KubeFields.NAMESPACE, Strings.create(scope.namespaces().get(0)));
		try {
			String version = r.cluster().version(ctx);
			if (version != null) result = result.assoc(KubeFields.VERSION, Strings.create(version));
		} catch (CoviaException e) {
			// The version is an aid: the survey's own reads say whether the cluster answers
		}
		return result;
	}

	/**
	 * What is wrong in a cluster, as far as the caller may see it: problems,
	 * things still in progress, and Warning events within {@code since}. It
	 * reports state, so a fault appears on every call until it is fixed.
	 */
	ACell health(RequestContext ctx, ACell input) {
		Review r = review(ctx, KubeInput.read("kubernetes:health", input, HEALTH_FIELDS));
		return r.survey().scope().addTo(Health.render(r.survey(), r.report())
			.assoc(KubeFields.CLUSTER, Strings.create(r.cluster().spec.name())));
	}

	/**
	 * Creates or updates a Secret from values made in the venue, given, or
	 * taken from the caller's own secret store, and says what it holds without
	 * showing a value. The cluster is the only store: keys already there are
	 * kept, generated keys are made again only when {@code rotate} names
	 * them, and nothing is written when nothing changes. A write never
	 * replaces what another writer did after the Secret was read.
	 */
	ACell secret(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:secret", input, SECRET_FIELDS);
		KubeClient c = cluster(ctx, in);
		String name = in.string("name");
		if (name == null) throw new InvalidInputException(SECRET_NAME_REQUIRED);
		checkName(name);
		Map<String, String> generate = keyMap(in.raw("generate"), "generate", "kind of value");
		Map<String, String> values = keyMap(in.raw("values"), "values", "text");
		Map<String, String> from = keyMap(in.raw("from"), "from", "s/NAME");
		if (generate.isEmpty() && values.isEmpty() && from.isEmpty()) throw new InvalidInputException(SECRET_EMPTY);
		Set<String> seen = new HashSet<>();
		for (Map<String, String> m : List.of(generate, values, from)) for (String k : m.keySet()) {
			if (!seen.add(k)) throw new InvalidInputException(KEY_TWICE.formatted(k));
		}
		for (var e : generate.entrySet()) {
			if (!Secrets.KINDS.contains(e.getValue())) {
				throw new InvalidInputException(UNKNOWN_GENERATOR.formatted(e.getKey(), e.getValue(),
					NearestNames.hint(e.getValue(), Secrets.KINDS), String.join(", ", Secrets.KINDS)));
			}
		}
		Set<String> rotate = rotate(in.raw("rotate"), generate.keySet());

		ResourceType type = c.resolve(ctx, "Secret", "v1");
		String ns = target(ctx, c, type, in.string("namespace"), ABILITY_WRITE);
		String described = Text.object("Secret", name, ns);
		String path = type.objectPath(ns, name);

		// From the caller's own store only, checked and resolved before anything is read or written
		Map<String, byte[]> taken = new TreeMap<>();
		for (var e : from.entrySet()) {
			String ref = e.getValue();
			if (!Engine.isSecretRef(ref)) throw new InvalidInputException(FROM_NOT_REF.formatted(e.getKey()));
			if (!engine.isOwnSecretRef(ref, ctx)) throw new ForbiddenException(FROM_OWN_ONLY.formatted(e.getKey(), ref));
			String value = engine.resolveSecret(ref, ctx, c.url(path));
			if (value == null) throw new InvalidInputException(FROM_MISSING.formatted(e.getKey(), ref));
			taken.put(e.getKey(), value.getBytes(StandardCharsets.UTF_8));
		}

		AMap<AString, ACell> existing = null;
		try {
			existing = RT.castMap(c.getJson(ctx, path, null, null, "get " + described));
		} catch (NotFoundException absent) {
			// A new Secret
		}
		String existingType = str(existing, "type");
		String requestedType = in.string("type");
		if (existingType != null && requestedType != null && !requestedType.equals(existingType)) {
			throw new InvalidInputException(TYPE_FIXED.formatted(described, existingType, requestedType));
		}
		String secretType = existingType != null ? existingType : requestedType != null ? requestedType : "Opaque";

		Map<String, byte[]> data = new TreeMap<>();
		AMap<AString, ACell> current = existing == null ? null : RT.castMap(existing.get(KubeFields.DATA));
		if (current != null) for (long i = 0; i < current.count(); i++) {
			var e = current.entryAt(i);
			if (e.getValue() instanceof AString b64) data.put(e.getKey().toString(), Base64.getDecoder().decode(b64.toString()));
		}
		Map<String, String> sources = new TreeMap<>();
		boolean changed = existing == null;
		for (var e : values.entrySet()) {
			byte[] bytes = e.getValue().getBytes(StandardCharsets.UTF_8);
			changed |= !Arrays.equals(data.put(e.getKey(), bytes), bytes);
			sources.put(e.getKey(), "value");
		}
		for (var e : taken.entrySet()) {
			changed |= !Arrays.equals(data.put(e.getKey(), e.getValue()), e.getValue());
			sources.put(e.getKey(), "from");
		}
		for (var e : generate.entrySet()) {
			if (data.containsKey(e.getKey()) && !rotate.contains(e.getKey())) {
				sources.put(e.getKey(), "kept");
				continue;
			}
			data.put(e.getKey(), Secrets.generate(e.getValue()));
			sources.put(e.getKey(), "generated");
			changed = true;
		}

		String outcome = existing == null ? "created" : changed ? "updated" : "unchanged";
		if (changed) {
			AMap<AString, ACell> encoded = Maps.empty();
			for (var e : data.entrySet()) {
				encoded = encoded.assoc(Strings.create(e.getKey()), Strings.create(Base64.getEncoder().encodeToString(e.getValue())));
			}
			AMap<AString, ACell> meta = Maps.of(KubeFields.NAME, Strings.create(name), KubeFields.NAMESPACE, Strings.create(ns));
			ACell version = existing == null ? null : RT.getIn(existing, KubeFields.METADATA, KubeFields.RESOURCE_VERSION);
			if (version != null) meta = meta.assoc(KubeFields.RESOURCE_VERSION, version);
			AMap<AString, ACell> body = Maps.of(
				KubeFields.API_VERSION, Strings.create("v1"),
				KubeFields.KIND, Strings.create("Secret"),
				KubeFields.METADATA, meta,
				KubeFields.TYPE, Strings.create(secretType),
				KubeFields.DATA, encoded);
			byte[] json = json(body);
			if (existing == null) {
				// A create, refused if another caller created it first, so no one is told of a seed that was replaced
				c.send(ctx, "POST", type.collectionPath(ns), KubeClient.query("fieldManager", KubeClient.SECRET_FIELD_MANAGER),
					json, KubeClient.JSON_TYPE, KubeClient.JSON_TYPE, "create " + described, KubeClient.SECRET_CONFLICT_HINT);
			} else {
				// Every key goes in, at the version they were read at: a change in between is refused, not overwritten
				c.send(ctx, "PATCH", path, KubeClient.query("fieldManager", KubeClient.SECRET_FIELD_MANAGER, "force", "true"),
					json, KubeClient.APPLY_TYPE, KubeClient.JSON_TYPE, "write " + described, KubeClient.SECRET_CONFLICT_HINT);
			}
		}

		AMap<AString, ACell> keys = Maps.empty();
		for (var e : data.entrySet()) {
			String source = sources.getOrDefault(e.getKey(), "kept");
			keys = keys.assoc(Strings.create(e.getKey()), Secrets.describe(e.getValue(), source, generate.get(e.getKey())));
		}
		return Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.NAMESPACE, Strings.create(ns),
			KubeFields.NAME, Strings.create(name),
			KubeFields.TYPE, Strings.create(secretType),
			KubeFields.RESULT, Strings.create(outcome),
			KubeFields.KEYS, keys);
	}

	/** An object of Secret key to text, empty when absent. */
	private static Map<String, String> keyMap(ACell cell, String field, String what) {
		Map<String, String> out = new TreeMap<>();
		if (cell == null) return out;
		AMap<AString, ACell> map = RT.castMap(cell);
		if (map == null) throw new InvalidInputException(NOT_KEY_MAP.formatted(field, what));
		for (long i = 0; i < map.count(); i++) {
			var e = map.entryAt(i);
			String key = String.valueOf(e.getKey());
			if (!Secrets.KEY.matcher(key).matches()) throw new InvalidInputException(BAD_KEY.formatted(key));
			ACell v = e.getValue();
			String text = v instanceof AString s ? s.toString() : (v instanceof CVMLong || v instanceof CVMDouble
				|| v instanceof CVMBool) ? v.toString() : null;
			if (text == null) throw new InvalidInputException(NOT_KEY_MAP.formatted(field, what));
			out.put(key, text);
		}
		return out;
	}

	/** The generated keys to make again: all of them for {@code true}, else those listed. */
	private static Set<String> rotate(ACell cell, Set<String> generated) {
		if (cell == null || cell == CVMBool.FALSE) return Set.of();
		if (cell == CVMBool.TRUE) return generated;
		List<String> listed = new ArrayList<>();
		if (cell instanceof AString s) listed.add(s.toString());
		else if (cell instanceof AVector<?> v) {
			for (long i = 0; i < v.count(); i++) {
				if (!(v.get(i) instanceof AString s)) throw new InvalidInputException(BAD_ROTATE);
				listed.add(s.toString());
			}
		} else {
			throw new InvalidInputException(BAD_ROTATE);
		}
		for (String k : listed) if (!generated.contains(k)) throw new InvalidInputException(ROTATE_NOT_GENERATED.formatted(k));
		return Set.copyOf(listed);
	}

	static String propagation(String value) {
		if (value == null) return "Background";
		return switch (value.toLowerCase(Locale.ROOT)) {
			case "background" -> "Background";
			case "foreground" -> "Foreground";
			case "orphan" -> "Orphan";
			default -> throw new InvalidInputException(BAD_PROPAGATION);
		};
	}
}
