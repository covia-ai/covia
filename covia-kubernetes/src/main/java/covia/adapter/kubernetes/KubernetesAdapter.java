package covia.adapter.kubernetes;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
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
	public static final String UNKNOWN_SETTING = "adapters.kubernetes: unknown setting %s (known: clusters, enabled)";
	public static final String CLUSTERS_NOT_OBJECT = "adapters.kubernetes.clusters must be an object of cluster name -> settings";

	/** Refusals of a call. */
	public static final String NO_CLUSTERS = "This venue has no Kubernetes clusters configured (adapters.kubernetes.clusters)";
	public static final String CLUSTER_REQUIRED = "cluster is required: you may use several clusters here (%s)";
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
	public static final String NOTE_EMPTY = "No %s %s.";
	public static final String NOTE_MORE = "More items exist: call again with continue set to this result's continue value.";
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
	/** Most pods a failed or timed-out wait describes. */
	static final int MAX_PODS_DESCRIBED = 5;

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

	private static final Pattern DURATION = Pattern.compile("(\\d{1,9})\\s*([smhd]?)");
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
			for (long i = 0; i < config.count(); i++) {
				ACell k = config.entryAt(i).getKey();
				if (!(k instanceof AString ks) || !KNOWN_KEYS.contains(ks)) {
					throw new ConfigurationException(UNKNOWN_SETTING.formatted(k));
				}
			}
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
			specs.add(ClusterSpec.parse(String.valueOf(e.getKey()), e.getValue(), strict));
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
			case "wait" -> in -> waitUntil(ctx, in);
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

	/** Whether the caller holds either ability on the cluster or on any namespace it is likely to use there. */
	private boolean mayUse(RequestContext ctx, KubeClient c) {
		List<String> scopes = new ArrayList<>();
		scopes.add(null);
		scopes.add(c.spec.defaultNamespace());
		scopes.addAll(c.spec.namespaces());
		for (String ns : scopes) {
			if (may(ctx, c, ns, ABILITY_READ) || may(ctx, c, ns, ABILITY_WRITE)) return true;
		}
		return false;
	}

	/** Refuses a caller with no grant on the cluster before anything is sent to it, discovery included. */
	private KubeClient usable(RequestContext ctx, KubeClient c) {
		if (!mayUse(ctx, c)) require(ctx, c, null, ABILITY_READ);
		return c;
	}

	/** The cluster a call names, or the one it may mean when it names none, once the caller may use it. */
	private KubeClient cluster(RequestContext ctx, String name) {
		Map<String, KubeClient> all = clusters;
		if (all.isEmpty()) throw new UnsupportedException(NO_CLUSTERS);
		if (name != null && all.containsKey(name)) return usable(ctx, all.get(name));
		if (name == null && all.size() == 1) return usable(ctx, all.values().iterator().next());
		List<String> usable = new ArrayList<>();
		for (KubeClient c : all.values()) if (mayUse(ctx, c)) usable.add(c.spec.name());
		String choices = usable.isEmpty() ? "none you may use" : String.join(", ", usable);
		if (name != null) throw new InvalidInputException(UNKNOWN_CLUSTER.formatted(name, choices));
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
		String ns = requested != null ? requested : c.spec.defaultNamespace();
		checkNamespace(ns);
		require(ctx, c, ns, ability);
		if (!c.spec.allows(ns)) {
			throw new ForbiddenException(NAMESPACE_OUT_OF_REACH.formatted(c.spec.name(), c.spec.namespaces(), ns));
		}
		return ns;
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

	// ------------------------------------------------------------ operations

	ACell clusters(RequestContext ctx, ACell input) {
		KubeInput.read("kubernetes:clusters", input, List.of());
		AVector<ACell> out = Vectors.empty();
		for (KubeClient c : clusters.values()) {
			if (!mayUse(ctx, c)) continue;
			ClusterSpec s = c.spec;
			AMap<AString, ACell> entry = Maps.of(
				KubeFields.NAME, Strings.create(s.name()),
				KubeFields.DEFAULT_NAMESPACE, Strings.create(s.defaultNamespace()),
				KubeFields.NAMESPACES, s.namespaces().isEmpty() ? KubeFields.ALL : strings(s.namespaces()));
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
		KubeClient c = cluster(ctx, in.string("cluster"));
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
			if (!t.shortNames().isEmpty()) row = row.assoc(KubeFields.SHORT_NAMES, strings(t.shortNames()));
			rows = rows.conj(row);
		}
		return Maps.of(KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.COUNT, CVMLong.create(rows.count()), KubeFields.RESOURCES, rows);
	}

	ACell get(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:get", input, GET_FIELDS);
		KubeClient c = cluster(ctx, in.string("cluster"));
		Named named = Named.of(in.string("kind"), in.string("name"));
		ResourceType type = c.resolve(ctx, named.kind(), in.string("apiVersion"));
		String ns = target(ctx, c, type, in.string("namespace"), ABILITY_READ);
		if (named.name() == null) throw new InvalidInputException(NAME_REQUIRED.formatted(type.kind(), "read", type.plural()));
		checkName(named.name());
		String action = "get " + Text.object(type.kind(), named.name(), ns);
		ACell object = c.getJson(ctx, type.objectPath(ns, named.name()), null, null, action);
		AMap<AString, ACell> map = RT.castMap(object);
		return map == null ? object : Views.clean(map);
	}

	ACell list(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:list", input, LIST_FIELDS);
		KubeClient c = cluster(ctx, in.string("cluster"));
		ResourceType type = c.resolve(ctx, in.string("kind"), in.string("apiVersion"));
		String requested = in.string("namespace");
		boolean all = in.flag("allNamespaces") || "*".equals(requested) || "all".equalsIgnoreCase(String.valueOf(requested));
		if (all) requested = null;
		boolean full = in.flag("full");
		Integer limitIn = in.integer("limit", 1, MAX_LIST_LIMIT);
		int limit = limitIn == null ? DEFAULT_LIST_LIMIT : limitIn;
		List<Pair> query = KubeClient.query(
			"labelSelector", in.string("labelSelector"),
			"fieldSelector", in.string("fieldSelector"),
			"limit", Integer.toString(limit),
			"continue", in.string("continue"));

		AMap<AString, ACell> result = Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.KIND, Strings.create(type.kind()),
			KubeFields.API_VERSION, Strings.create(type.apiVersion()));
		String where;
		List<String> namespaces = new ArrayList<>();   // one list call per entry; null entry = whole cluster
		if (!type.namespaced()) {
			target(ctx, c, type, null, ABILITY_READ);
			namespaces.add(null);
			where = "on the cluster";
		} else if (all && c.spec.reachesClusterScope()) {
			require(ctx, c, null, ABILITY_READ);
			namespaces.add(null);
			result = result.assoc(KubeFields.ALL_NAMESPACES, CVMBool.TRUE);
			where = "in any namespace";
		} else if (all) {
			for (String ns : c.spec.namespaces()) {
				require(ctx, c, ns, ABILITY_READ);
				namespaces.add(ns);
			}
			result = result.assoc(KubeFields.NAMESPACES, strings(c.spec.namespaces()));
			where = "in namespaces " + c.spec.namespaces();
		} else {
			String ns = target(ctx, c, type, requested, ABILITY_READ);
			namespaces.add(ns);
			result = result.assoc(KubeFields.NAMESPACE, Strings.create(ns));
			where = "in namespace \"" + ns + "\"";
		}
		boolean spanning = (type.namespaced() && namespaces.size() == 1 && namespaces.get(0) == null) || namespaces.size() > 1;
		String action = "list " + type.plural() + " " + where;

		if (full) {
			AVector<ACell> items = Vectors.empty();
			String next = null;
			for (String ns : namespaces) {
				ACell list = c.getJson(ctx, type.collectionPath(ns), query, null, action);
				AVector<ACell> found = RT.ensureVector(RT.getIn(list, KubeFields.ITEMS));
				if (found != null) for (long i = 0; i < found.count(); i++) {
					AMap<AString, ACell> item = RT.castMap(found.get(i));
					if (item == null) continue;
					// List items carry no kind or apiVersion of their own
					item = item.assoc(KubeFields.API_VERSION, Strings.create(type.apiVersion()))
						.assoc(KubeFields.KIND, Strings.create(type.kind()));
					items = items.conj(Views.clean(item));
				}
				if (namespaces.size() == 1) next = Manifests.str(RT.getIn(list, KubeFields.METADATA, KubeFields.CONTINUE));
			}
			result = result.assoc(KubeFields.COUNT, CVMLong.create(items.count())).assoc(KubeFields.ITEMS, items);
			return finishList(result, items.count(), next, type, where);
		}
		Views.Table table = null;
		for (String ns : namespaces) {
			ACell answer = c.getJson(ctx, type.collectionPath(ns), query, KubeClient.TABLE_TYPE, action);
			Views.Table t = "Table".equals(Manifests.str(RT.getIn(answer, KubeFields.KIND)))
				? Views.table(answer, spanning) : Views.fromList(answer, spanning);
			table = table == null ? t : table.plus(t);
		}
		String next = namespaces.size() == 1 ? table.next() : null;
		result = result.assoc(KubeFields.COUNT, CVMLong.create(table.rows().count()))
			.assoc(KubeFields.COLUMNS, table.columns()).assoc(KubeFields.ROWS, table.rows());
		return finishList(result, table.rows().count(), next, type, where);
	}

	private static ACell finishList(AMap<AString, ACell> result, long count, String next, ResourceType type, String where) {
		if (next != null) {
			result = result.assoc(KubeFields.CONTINUE, Strings.create(next)).assoc(KubeFields.NOTE, Strings.create(NOTE_MORE));
		} else if (count == 0) {
			result = result.assoc(KubeFields.NOTE, Strings.create(NOTE_EMPTY.formatted(type.plural(), where)));
		}
		return result;
	}

	ACell logs(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:logs", input, LOGS_FIELDS);
		KubeClient c = cluster(ctx, in.string("cluster"));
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
		List<Pair> query = KubeClient.query(
			"container", container,
			"tailLines", Integer.toString(tail),
			"sinceSeconds", since(in.raw("since")),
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
			(previous ? " in its previous run" : "") + (in.raw("since") != null ? " in that time" : "")));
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
		String selector = selectorOf(type, object);
		if (selector == null) throw new InvalidInputException(NO_SELECTOR.formatted(described));
		AVector<ACell> items = podsMatching(ctx, c, ns, selector, described);
		record Candidate(String name, boolean ready, String created) {}
		List<Candidate> candidates = new ArrayList<>();
		if (items != null) for (long i = 0; i < items.count(); i++) {
			ACell p = items.get(i);
			String podName = Manifests.str(RT.getIn(p, KubeFields.METADATA, KubeFields.NAME));
			if (podName == null) continue;
			String created = Manifests.str(RT.getIn(p, KubeFields.METADATA, KubeFields.CREATION_TIMESTAMP));
			candidates.add(new Candidate(podName, running(p), created == null ? "" : created));
		}
		if (candidates.isEmpty()) throw new NotFoundException(NO_PODS.formatted(described, selector), described);
		candidates.sort((a, b) -> a.ready() != b.ready() ? (a.ready() ? -1 : 1) : b.created().compareTo(a.created()));
		List<String> out = new ArrayList<>();
		for (Candidate cand : candidates) out.add(cand.name());
		return out;
	}

	/**
	 * The label selector, as {@code k=v,…}, by which a workload of {@code type}
	 * finds its pods: a Service's {@code spec.selector}, another kind's
	 * {@code spec.selector.matchLabels}. Null when it has none.
	 */
	private static String selectorOf(ResourceType type, ACell object) {
		AMap<AString, ACell> labels = "Service".equals(type.kind())
			? RT.castMap(RT.getIn(object, KubeFields.SPEC, KubeFields.SELECTOR))
			: RT.castMap(RT.getIn(object, KubeFields.SPEC, KubeFields.SELECTOR, KubeFields.MATCH_LABELS));
		if (labels == null || labels.isEmpty()) return null;
		List<String> terms = new ArrayList<>();
		for (long i = 0; i < labels.count(); i++) {
			var e = labels.entryAt(i);
			terms.add(e.getKey() + "=" + e.getValue());
		}
		return String.join(",", terms);
	}

	/** The pods in {@code ns} that {@code selector} matches, as full objects. */
	private static AVector<ACell> podsMatching(RequestContext ctx, KubeClient c, String ns, String selector, String described) {
		ACell list = c.getJson(ctx, "/api/v1/namespaces/" + ns + "/pods", KubeClient.query("labelSelector", selector),
			null, "list the pods of " + described);
		return RT.ensureVector(RT.getIn(list, KubeFields.ITEMS));
	}

	/** Whether a pod is running with every container ready. */
	private static boolean running(ACell pod) {
		if (!"Running".equals(Manifests.str(RT.getIn(pod, KubeFields.STATUS, KubeFields.PHASE)))) return false;
		AVector<ACell> statuses = RT.ensureVector(RT.getIn(pod, KubeFields.STATUS, KubeFields.CONTAINER_STATUSES));
		if (statuses == null) return false;
		for (long i = 0; i < statuses.count(); i++) {
			if (!(RT.getIn(statuses.get(i), KubeFields.READY) instanceof CVMBool b) || !b.booleanValue()) return false;
		}
		return true;
	}

	/** {@code since} as seconds: a number, or a duration such as {@code 10m}. */
	static String since(ACell cell) {
		if (cell == null) return null;
		return Long.toString(seconds(cell, BAD_SINCE, 1, Long.MAX_VALUE));
	}

	/** A wait's {@code timeout} in seconds: {@link #DEFAULT_WAIT_SECONDS} when absent, zero to look once. */
	static long timeout(ACell cell) {
		if (cell == null) return DEFAULT_WAIT_SECONDS;
		return seconds(cell, BAD_TIMEOUT, 0, MAX_WAIT_SECONDS);
	}

	/** A number of seconds, or a duration such as {@code 10m}, within bounds; else refused with {@code refusal}. */
	private static long seconds(ACell cell, String refusal, long min, long max) {
		String text = cell instanceof CVMLong n ? n.toString() : cell instanceof AString s ? s.toString().trim() : null;
		if (text == null) throw new InvalidInputException(refusal);
		Matcher m = DURATION.matcher(text.toLowerCase(Locale.ROOT));
		if (!m.matches()) throw new InvalidInputException(refusal);
		long n = Long.parseLong(m.group(1));
		long seconds = switch (m.group(2)) {
			case "m" -> n * 60;
			case "h" -> n * 3600;
			case "d" -> n * 86400;
			default -> n;
		};
		if (seconds < min || seconds > max) throw new InvalidInputException(refusal);
		return seconds;
	}

	/** Seconds as a caller would write them: {@code 1h}, {@code 5m}, {@code 90s}. */
	static String duration(long seconds) {
		if (seconds > 0 && seconds % 3600 == 0) return seconds / 3600 + "h";
		if (seconds > 0 && seconds % 60 == 0) return seconds / 60 + "m";
		return seconds + "s";
	}

	ACell apply(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:apply", input, APPLY_FIELDS);
		KubeClient c = cluster(ctx, in.string("cluster"));
		List<AMap<AString, ACell>> objects = Manifests.read(in.raw("manifest"));
		String namespaceIn = in.string("namespace");
		boolean dryRun = in.flag("dryRun");
		boolean force = in.flag("force");

		// Everything is resolved and authorised before anything is sent
		record Planned(ResourceType type, String namespace, String name, AMap<AString, ACell> body) {
			String described() {
				return Text.object(type.kind(), name, namespace);
			}
		}
		List<Planned> plan = new ArrayList<>();
		for (AMap<AString, ACell> o : objects) {
			String apiVersion = Manifests.str(o.get(KubeFields.API_VERSION));
			ResourceType type = c.resolve(ctx, Manifests.kindOf(o), apiVersion);
			String name = Manifests.nameOf(o);
			checkName(name);
			String own = Manifests.namespaceOf(o);
			String ns = target(ctx, c, type, own != null ? own : namespaceIn, ABILITY_WRITE);
			plan.add(new Planned(type, ns, name, Manifests.forApply(o, ns)));
		}

		AVector<ACell> applied = Vectors.empty();
		List<String> done = new ArrayList<>();
		for (int i = 0; i < plan.size(); i++) {
			Planned p = plan.get(i);
			List<Pair> query = KubeClient.query(
				"fieldManager", KubeClient.FIELD_MANAGER,
				"force", force ? "true" : null,
				"dryRun", dryRun ? "All" : null);
			KubeClient.Answer answer;
			try {
				answer = c.send(ctx, "PATCH", p.type().objectPath(p.namespace(), p.name()), query,
					JSON.toString(p.body()).getBytes(StandardCharsets.UTF_8), KubeClient.APPLY_TYPE, KubeClient.JSON_TYPE,
					"apply " + p.described(), KubeClient.APPLY_CONFLICT_HINT);
			} catch (RuntimeException e) {
				if (done.isEmpty()) throw e;
				List<String> rest = new ArrayList<>();
				for (int j = i + 1; j < plan.size(); j++) rest.add(plan.get(j).described());
				String context = APPLIED_BEFORE.formatted(String.join(", ", done))
					+ (rest.isEmpty() ? "" : NOT_ATTEMPTED.formatted(String.join(", ", rest)));
				throw withContext(e, context);
			}
			String outcome = answer.status() == 201 ? "created" : "configured";
			AMap<AString, ACell> entry = Maps.of(
				KubeFields.KIND, Strings.create(p.type().kind()),
				KubeFields.NAME, Strings.create(p.name()),
				KubeFields.RESULT, Strings.create(dryRun ? outcome + " (dry run)" : outcome));
			if (p.namespace() != null) entry = entry.assoc(KubeFields.NAMESPACE, Strings.create(p.namespace()));
			applied = applied.conj(entry);
			done.add(p.described());
		}
		AMap<AString, ACell> result = Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.APPLIED, applied);
		if (dryRun) result = result.assoc(KubeFields.DRY_RUN, CVMBool.TRUE).assoc(KubeFields.NOTE, Strings.create(NOTE_DRY_RUN));
		return result;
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
		KubeClient c = cluster(ctx, in.string("cluster"));
		Named named = Named.of(in.string("kind"), in.string("name"));
		ResourceType type = c.resolve(ctx, named.kind(), in.string("apiVersion"));
		String ns = target(ctx, c, type, in.string("namespace"), ABILITY_WRITE);
		if (named.name() == null) throw new InvalidInputException(NAME_REQUIRED.formatted(type.kind(), "delete", type.plural()));
		checkName(named.name());
		String propagation = propagation(in.string("propagation"));
		boolean dryRun = in.flag("dryRun");
		String described = Text.object(type.kind(), named.name(), ns);
		AMap<AString, ACell> result = Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.KIND, Strings.create(type.kind()),
			KubeFields.NAME, Strings.create(named.name()));
		if (ns != null) result = result.assoc(KubeFields.NAMESPACE, Strings.create(ns));
		try {
			c.send(ctx, "DELETE", type.objectPath(ns, named.name()),
				KubeClient.query("propagationPolicy", propagation, "dryRun", dryRun ? "All" : null),
				null, null, KubeClient.JSON_TYPE, "delete " + described);
		} catch (NotFoundException absent) {
			return result.assoc(KubeFields.DELETED, CVMBool.FALSE)
				.assoc(KubeFields.NOTE, Strings.create(NOTE_ABSENT.formatted(described)));
		}
		return result.assoc(KubeFields.DELETED, CVMBool.create(!dryRun))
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
		KubeClient c = cluster(ctx, in.string("cluster"));
		Named named = Named.of(in.string("kind"), in.string("name"));
		ResourceType type = c.resolve(ctx, named.kind(), in.string("apiVersion"));
		String ns = target(ctx, c, type, in.string("namespace"), ABILITY_WRITE);
		if (named.name() == null) throw new InvalidInputException(NAME_REQUIRED.formatted(type.kind(), "scale", type.plural()));
		checkName(named.name());
		String described = Text.object(type.kind(), named.name(), ns);
		Integer replicas = in.integer("replicas", 0, MAX_REPLICAS);
		if (replicas == null) throw new InvalidInputException(REPLICAS_REQUIRED.formatted(described));
		if (!type.scalable()) {
			Set<String> kinds = new TreeSet<>();
			for (ResourceType t : c.catalog(ctx, false).types()) if (t.scalable()) kinds.add(t.kind());
			throw new InvalidInputException(NOT_SCALABLE.formatted(described, c.spec.name(), type.plural(),
				kinds.isEmpty() ? "none" : String.join(", ", kinds)));
		}
		String path = type.objectPath(ns, named.name()) + "/scale";
		ACell current = c.getJson(ctx, path, null, null, "get " + described);
		long previous = RT.getIn(current, KubeFields.SPEC, KubeFields.REPLICAS) instanceof CVMLong n ? n.longValue() : 0;
		AMap<AString, ACell> result = Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.KIND, Strings.create(type.kind()),
			KubeFields.NAME, Strings.create(named.name()),
			KubeFields.NAMESPACE, Strings.create(ns),
			KubeFields.REPLICAS, CVMLong.create(replicas),
			KubeFields.PREVIOUS, CVMLong.create(previous));
		if (previous == replicas) {
			return result.assoc(KubeFields.RESULT, Strings.create("unchanged"))
				.assoc(KubeFields.NOTE, Strings.create(NOTE_SCALE_UNCHANGED.formatted(replicas)));
		}
		AMap<AString, ACell> patch = Maps.of(KubeFields.SPEC, Maps.of(KubeFields.REPLICAS, CVMLong.create(replicas)));
		c.send(ctx, "PATCH", path, KubeClient.query("fieldManager", KubeClient.SCALE_FIELD_MANAGER),
			JSON.toString(patch).getBytes(StandardCharsets.UTF_8), KubeClient.MERGE_PATCH_TYPE, KubeClient.JSON_TYPE,
			"scale " + described);
		return result.assoc(KubeFields.RESULT, Strings.create("scaled")).assoc(KubeFields.NOTE, Strings.create(NOTE_SCALED));
	}

	/**
	 * Replaces a workload's pods, as {@code kubectl rollout restart} does: its
	 * pod template is stamped with the time, under its own field manager, and
	 * the controller rolls the pods out again by its update strategy.
	 */
	ACell restart(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:restart", input, RESTART_FIELDS);
		KubeClient c = cluster(ctx, in.string("cluster"));
		Named named = Named.of(in.string("kind"), in.string("name"));
		ResourceType type = c.resolve(ctx, named.kind(), null);
		String ns = target(ctx, c, type, in.string("namespace"), ABILITY_WRITE);
		if (named.name() == null) throw new InvalidInputException(NAME_REQUIRED.formatted(type.kind(), "restart", type.plural()));
		checkName(named.name());
		String described = Text.object(type.kind(), named.name(), ns);
		if (!type.group().equals("apps") || !RESTARTABLE.contains(type.kind())) {
			throw new InvalidInputException(NOT_RESTARTABLE.formatted(described));
		}
		String at = Instant.ofEpochMilli(engine.currentTimestamp().longValue()).toString();
		AMap<AString, ACell> patch = Maps.of(KubeFields.SPEC, Maps.of(KubeFields.TEMPLATE, Maps.of(KubeFields.METADATA,
			Maps.of(KubeFields.ANNOTATIONS, Maps.of(KubeFields.RESTARTED_AT_ANNOTATION, Strings.create(at))))));
		String action = "restart " + described;
		KubeClient.Answer answer = c.send(ctx, "PATCH", type.objectPath(ns, named.name()),
			KubeClient.query("fieldManager", KubeClient.RESTART_FIELD_MANAGER),
			JSON.toString(patch).getBytes(StandardCharsets.UTF_8), KubeClient.MERGE_PATCH_TYPE, KubeClient.JSON_TYPE, action);
		boolean paused = RT.getIn(c.json(answer, action), KubeFields.SPEC, KubeFields.PAUSED) == CVMBool.TRUE;
		return Maps.of(
			KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.KIND, Strings.create(type.kind()),
			KubeFields.NAME, Strings.create(named.name()),
			KubeFields.NAMESPACE, Strings.create(ns),
			KubeFields.RESTARTED_AT, Strings.create(at),
			KubeFields.NOTE, Strings.create(paused ? NOTE_PAUSED : NOTE_RESTARTED));
	}

	/**
	 * Waits until an object is ready, deleted or has a condition, by watching
	 * it, as {@code kubectl rollout status} and {@code kubectl wait} do. The
	 * job runs until then, or until the timeout, when it fails saying where the
	 * object stands and, for a workload, which of its pods are not ready and
	 * why. A state that will not change by itself, such as a rollout past its
	 * progress deadline or a failed Job, fails at once.
	 */
	ACell waitUntil(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:wait", input, WAIT_FIELDS);
		KubeClient c = cluster(ctx, in.string("cluster"));
		Named named = Named.of(in.string("kind"), in.string("name"));
		ResourceType type = c.resolve(ctx, named.kind(), in.string("apiVersion"));
		String ns = target(ctx, c, type, in.string("namespace"), ABILITY_READ);
		if (named.name() == null) throw new InvalidInputException(NAME_REQUIRED.formatted(type.kind(), "wait for", type.plural()));
		checkName(named.name());
		Readiness.Goal goal = Readiness.Goal.parse(in.string("for"));
		long timeout = timeout(in.raw("timeout"));
		String described = Text.object(type.kind(), named.name(), ns);
		String path = type.objectPath(ns, named.name());
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);

		// Where the object stands, updated by each event of the watch
		final class Watched {
			ACell object;
			String version;
			Readiness.Verdict verdict;
			boolean expired;

			void see(ACell o) {
				object = o;
				if (o != null) version = Manifests.str(RT.getIn(o, KubeFields.METADATA, KubeFields.RESOURCE_VERSION));
				verdict = Readiness.judge(goal, type, o);
			}
		}
		Watched w = new Watched();
		w.see(look(ctx, c, path, goal, described));
		String action = "watch " + described;
		while (w.verdict.state() == Readiness.State.WAITING) {
			long remaining = deadline - System.nanoTime();
			if (remaining <= 0) break;
			long round = Math.max(1, Math.min(KubeClient.WATCH_ROUND_SECONDS, TimeUnit.NANOSECONDS.toSeconds(remaining) + 1));
			List<Pair> query = KubeClient.query(
				"watch", "true",
				"fieldSelector", "metadata.name=" + named.name(),
				"resourceVersion", w.version,
				"allowWatchBookmarks", "true",
				"timeoutSeconds", Long.toString(round));
			w.expired = false;
			c.watch(ctx, type.collectionPath(ns), query, action, event -> {
				String kind = Manifests.str(RT.getIn(event, KubeFields.TYPE));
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
						String version = Manifests.str(RT.getIn(object, KubeFields.METADATA, KubeFields.RESOURCE_VERSION));
						if (version != null) w.version = version;
					}
					case "ERROR" -> {
						// 410 Gone: the version watched from is too old to resume from, so look again
						long code = RT.getIn(object, KubeFields.CODE) instanceof CVMLong n ? n.longValue() : 0;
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
			if (w.expired) w.see(look(ctx, c, path, goal, described));
		}

		Readiness.Verdict v = w.verdict;
		if (v.state() == Readiness.State.MET) {
			AMap<AString, ACell> result = Maps.of(
				KubeFields.CLUSTER, Strings.create(c.spec.name()),
				KubeFields.KIND, Strings.create(type.kind()),
				KubeFields.NAME, Strings.create(named.name()),
				KubeFields.FOR, Strings.create(goal.describe()),
				KubeFields.MET, CVMBool.TRUE,
				KubeFields.STATE, Strings.create(v.detail()));
			if (ns != null) result = result.assoc(KubeFields.NAMESPACE, Strings.create(ns));
			return result;
		}
		String pods = goal.kind() == Readiness.Kind.DELETED ? "" : podsNotReady(ctx, c, type, ns, w.object, described);
		if (v.state() == Readiness.State.FAILED) {
			throw new InvalidStateException(WILL_NOT_BE.formatted(described, goal.describe(), v.detail()) + pods);
		}
		if (timeout == 0) throw new UnavailableException(NOT_YET.formatted(described, goal.describe(), v.detail()) + pods);
		throw new UnavailableException(GAVE_UP.formatted(duration(timeout), described, goal.describe(), v.detail()) + pods);
	}

	/** The object at {@code path}, or null when it is not there and that is what a wait for deletion wants. */
	private static ACell look(RequestContext ctx, KubeClient c, String path, Readiness.Goal goal, String described) {
		try {
			return c.getJson(ctx, path, null, null, "get " + described);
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
	private String podsNotReady(RequestContext ctx, KubeClient c, ResourceType type, String ns, ACell object, String described) {
		if (object == null || ns == null || type.kind().equals("Pod") || !SELECTOR_KINDS.contains(type.kind())) return "";
		String selector = selectorOf(type, object);
		if (selector == null) return "";
		AVector<ACell> pods;
		try {
			pods = podsMatching(ctx, c, ns, selector, described);
		} catch (CoviaException e) {
			return "";
		}
		List<String> problems = new ArrayList<>();
		int notReady = 0;
		if (pods != null) for (long i = 0; i < pods.count(); i++) {
			String problem = Readiness.podProblem(pods.get(i));
			if (problem == null) continue;
			notReady++;
			if (problems.size() < MAX_PODS_DESCRIBED) {
				problems.add(Manifests.str(RT.getIn(pods.get(i), KubeFields.METADATA, KubeFields.NAME)) + " (" + problem + ")");
			}
		}
		if (problems.isEmpty()) return "";
		String more = notReady > problems.size() ? "; and " + (notReady - problems.size()) + " more" : "";
		return PODS_NOT_READY.formatted(String.join("; ", problems) + more);
	}

	/**
	 * What a cluster looks like to the caller: its nodes, what each namespace
	 * runs, the API groups installed beyond Kubernetes' own, which tools write
	 * its workloads, its storage classes and how many problems it has.
	 */
	ACell overview(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:overview", input, OVERVIEW_FIELDS);
		KubeClient c = cluster(ctx, in.string("cluster"));
		Survey.Scope scope = surveyScope(ctx, c, in);
		ResourceCatalog catalog = c.catalog(ctx, false);
		Survey survey = Survey.read(ctx, c, catalog, scope);
		Health.Report report = Health.judge(survey, engine.currentTimestamp().longValue(), DEFAULT_SINCE_SECONDS);
		AMap<AString, ACell> result = Maps.of(KubeFields.CLUSTER, Strings.create(c.spec.name()),
			KubeFields.SERVER, Strings.create(c.serverOrigin()));
		try {
			String version = c.version(ctx);
			if (version != null) result = result.assoc(KubeFields.VERSION, Strings.create(version));
		} catch (CoviaException e) {
			// The version is an aid: the survey's own reads say whether the cluster answers
		}
		// The namespaces read are the rows of the overview's namespace table, so the scope adds only the rest
		if (scope.wholeCluster()) result = result.assoc(KubeFields.ALL_NAMESPACES, CVMBool.TRUE);
		if (scope.requested()) result = result.assoc(KubeFields.NAMESPACE, Strings.create(scope.namespaces().get(0)));
		AMap<AString, ACell> rendered = Overview.render(survey, report, catalog);
		for (long i = 0; i < rendered.count(); i++) result = result.assoc(rendered.entryAt(i).getKey(), rendered.entryAt(i).getValue());
		return withUnchecked(result, survey);
	}

	/**
	 * What is wrong in a cluster, as far as the caller may see it: problems,
	 * things still in progress, and Warning events within {@code since}. It
	 * reports state, so a fault appears on every call until it is fixed.
	 */
	ACell health(RequestContext ctx, ACell input) {
		KubeInput in = KubeInput.read("kubernetes:health", input, HEALTH_FIELDS);
		KubeClient c = cluster(ctx, in.string("cluster"));
		long since = in.has("since") ? seconds(in.raw("since"), BAD_SINCE, 1, Long.MAX_VALUE) : DEFAULT_SINCE_SECONDS;
		Survey.Scope scope = surveyScope(ctx, c, in);
		Survey survey = Survey.read(ctx, c, c.catalog(ctx, false), scope);
		long now = engine.currentTimestamp().longValue();
		Health.Report report = Health.judge(survey, now, since);

		AMap<AString, ACell> result = withScope(Maps.of(KubeFields.CLUSTER, Strings.create(c.spec.name())), scope);
		AMap<AString, ACell> checked = Maps.empty();
		List<String> counted = new ArrayList<>();
		for (var e : report.checked().entrySet()) {
			checked = checked.assoc(Strings.create(e.getKey()), CVMLong.create(e.getValue()));
			counted.add(e.getValue() + " " + e.getKey());
		}
		AVector<ACell> problems = Vectors.empty();
		for (Health.Finding f : report.at(Health.Level.PROBLEM)) problems = problems.conj(f.toCell());
		AVector<ACell> inProgress = Vectors.empty();
		for (Health.Finding f : report.at(Health.Level.IN_PROGRESS)) inProgress = inProgress.conj(f.toCell());
		AVector<ACell> warnings = Vectors.empty();
		for (Health.Warning w : report.warnings()) warnings = warnings.conj(w.toCell());
		result = result.assoc(KubeFields.CHECKED_AT, Strings.create(Instant.ofEpochMilli(now).toString()))
			.assoc(KubeFields.SINCE, Strings.create(duration(since)))
			.assoc(KubeFields.CHECKED, checked)
			.assoc(KubeFields.PROBLEMS, problems)
			.assoc(KubeFields.IN_PROGRESS, inProgress)
			.assoc(KubeFields.WARNINGS, warnings);
		StringBuilder note = new StringBuilder();
		if (problems.isEmpty() && inProgress.isEmpty()) {
			String last = counted.remove(counted.size() - 1);
			note.append(Health.NOTE_NONE.formatted(String.join(", ", counted) + " and " + last));
		}
		if (report.warningTotal() > report.warnings().size()) {
			note.append(Health.NOTE_MORE_WARNINGS.formatted(report.warnings().size(), report.warningTotal()));
		}
		if (!survey.unchecked().isEmpty()) note.append(Health.NOTE_UNCHECKED);
		if (!note.isEmpty()) result = result.assoc(KubeFields.NOTE, Strings.create(note.toString().strip()));
		return withUnchecked(result, survey);
	}

	/**
	 * Where a survey reads, once the caller may read there: the namespace
	 * asked for; else the whole cluster for a caller who may read it all;
	 * else every namespace the caller may read within the allow-list.
	 */
	private Survey.Scope surveyScope(RequestContext ctx, KubeClient c, KubeInput in) {
		String requested = in.string("namespace");
		boolean all = in.flag("allNamespaces") || "*".equals(requested) || "all".equalsIgnoreCase(String.valueOf(requested));
		boolean clusterRead = c.spec.reachesClusterScope() && may(ctx, c, null, ABILITY_READ);
		String refusal = clusterRead ? null : !c.spec.reachesClusterScope()
			? Survey.CLUSTER_LIMITED.formatted(c.spec.name(), c.spec.namespaces())
			: Survey.NO_CLUSTER_GRANT.formatted(c.spec.name());
		if (requested != null && !all) {
			checkNamespace(requested);
			require(ctx, c, requested, ABILITY_READ);
			if (!c.spec.allows(requested)) {
				throw new ForbiddenException(NAMESPACE_OUT_OF_REACH.formatted(c.spec.name(), c.spec.namespaces(), requested));
			}
			return Survey.Scope.namespace(requested, refusal);
		}
		if (clusterRead) return Survey.Scope.cluster();
		List<String> candidates = c.spec.namespaces().isEmpty() ? clusterNamespaces(ctx, c) : c.spec.namespaces();
		List<String> readable = new ArrayList<>();
		for (String ns : candidates) {
			if (c.spec.allows(ns) && may(ctx, c, ns, ABILITY_READ)) readable.add(ns);
		}
		if (readable.isEmpty()) require(ctx, c, null, ABILITY_READ);
		return Survey.Scope.namespaces(readable, refusal);
	}

	/**
	 * The names of the cluster's namespaces, read with the venue's account to
	 * find those a caller may read; the default namespace alone when the
	 * cluster does not let the venue list them.
	 */
	private static List<String> clusterNamespaces(RequestContext ctx, KubeClient c) {
		ResourceType type = c.resolve(ctx, "Namespace", "v1");
		List<String> names = new ArrayList<>();
		String next = null;
		try {
			do {
				ACell page = c.getJson(ctx, type.collectionPath(null),
					KubeClient.query("limit", Integer.toString(Survey.PAGE), "continue", next), Survey.METADATA_TYPE, "list namespaces");
				AVector<ACell> items = RT.ensureVector(RT.getIn(page, KubeFields.ITEMS));
				if (items != null) for (long i = 0; i < items.count(); i++) {
					String name = Manifests.str(RT.getIn(items.get(i), KubeFields.METADATA, KubeFields.NAME));
					if (name != null) names.add(name);
				}
				next = Manifests.str(RT.getIn(page, KubeFields.METADATA, KubeFields.CONTINUE));
			} while (next != null);
		} catch (ForbiddenException refused) {
			return List.of(c.spec.defaultNamespace());
		}
		return names;
	}

	/** {@code namespace}, {@code namespaces} or {@code allNamespaces: true}, as {@code kubernetes:list} reports where it looked. */
	private static AMap<AString, ACell> withScope(AMap<AString, ACell> result, Survey.Scope scope) {
		if (scope.wholeCluster()) return result.assoc(KubeFields.ALL_NAMESPACES, CVMBool.TRUE);
		if (scope.requested()) return result.assoc(KubeFields.NAMESPACE, Strings.create(scope.namespaces().get(0)));
		return result.assoc(KubeFields.NAMESPACES, strings(scope.namespaces()));
	}

	private static AMap<AString, ACell> withUnchecked(AMap<AString, ACell> result, Survey survey) {
		if (survey.unchecked().isEmpty()) return result;
		AVector<ACell> v = Vectors.empty();
		for (Survey.Unchecked u : survey.unchecked()) {
			v = v.conj(Maps.of(KubeFields.WHAT, Strings.create(u.what()), KubeFields.WHY, Strings.create(u.why())));
		}
		return result.assoc(KubeFields.UNCHECKED, v);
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
		KubeClient c = cluster(ctx, in.string("cluster"));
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
		String existingType = existing == null ? null : Manifests.str(existing.get(KubeFields.TYPE));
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
			byte[] json = JSON.toString(body).getBytes(StandardCharsets.UTF_8);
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

	private static AVector<ACell> strings(List<String> values) {
		AVector<ACell> out = Vectors.empty();
		for (String v : values) out = out.conj(Strings.create(v));
		return out;
	}
}
