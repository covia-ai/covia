package covia.adapter.kubernetes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import covia.exception.CoviaException;
import covia.venue.RequestContext;

/**
 * One read of what a caller may see of a cluster: the objects of a fixed set
 * of kinds, every list read to its end, and what could not be read and why.
 * It is the shared ground of {@code kubernetes:overview}, which counts what is
 * there, and {@code kubernetes:health}, which judges it ({@link Health}).
 *
 * <p>Nothing missing is ever taken as healthy: a kind the cluster does not
 * serve, a list its RBAC refuses, a cluster-wide kind the caller may not read
 * and a list too long to read whole are each named in {@link #unchecked()}.</p>
 */
final class Survey {

	/** A kind the survey reads, by its group and kind, with its resource name for messages. */
	record Part(String group, String kind, String plural) {}

	static final Part NODES = new Part("", "Node", "nodes");
	static final Part NAMESPACES = new Part("", "Namespace", "namespaces");
	static final Part STORAGE_CLASSES = new Part("storage.k8s.io", "StorageClass", "storageclasses");
	static final Part PODS = new Part("", "Pod", "pods");
	static final Part SERVICES = new Part("", "Service", "services");
	static final Part CLAIMS = new Part("", "PersistentVolumeClaim", "persistentvolumeclaims");
	static final Part EVENTS = new Part("", "Event", "events");
	static final Part DEPLOYMENTS = new Part("apps", "Deployment", "deployments");
	static final Part STATEFUL_SETS = new Part("apps", "StatefulSet", "statefulsets");
	static final Part DAEMON_SETS = new Part("apps", "DaemonSet", "daemonsets");
	static final Part REPLICA_SETS = new Part("apps", "ReplicaSet", "replicasets");
	static final Part JOBS = new Part("batch", "Job", "jobs");
	static final Part CRON_JOBS = new Part("batch", "CronJob", "cronjobs");
	static final Part ENDPOINT_SLICES = new Part("discovery.k8s.io", "EndpointSlice", "endpointslices");
	static final Part INGRESSES = new Part("networking.k8s.io", "Ingress", "ingresses");

	static final List<Part> PARTS = List.of(NODES, NAMESPACES, STORAGE_CLASSES, PODS, SERVICES, CLAIMS, EVENTS,
		DEPLOYMENTS, STATEFUL_SETS, DAEMON_SETS, REPLICA_SETS, JOBS, CRON_JOBS, ENDPOINT_SLICES, INGRESSES);

	public static final String NOT_SERVED = "cluster '%s' serves no %s";
	public static final String CLUSTER_LIMITED = "cluster '%s' is limited to namespaces %s";
	public static final String NO_CLUSTER_GRANT = "you may read only some namespaces of cluster '%s', not the whole cluster";
	public static final String CUT_SHORT = "more than %d %s; only the first %d were read";
	public static final String IN_NAMESPACE = "%s in namespace \"%s\"";

	/** Most objects of one kind read from one namespace, or from the whole cluster. */
	static final int MAX_OBJECTS = 5000;
	/** Only the metadata of each object, for kinds the survey reads only to follow ownership. */
	static final String METADATA_TYPE = "application/json;as=PartialObjectMetadataList;g=meta.k8s.io;v=v1,application/json";

	/** Something not read, by resource name, and why. */
	record Unchecked(String what, String why) {}

	private final Scope scope;
	private final Map<String, List<AMap<AString, ACell>>> objects;
	/** {@code kind/namespace} for each list read whole; the namespace is empty for a whole-cluster read. */
	private final Set<String> covered;
	private final List<Unchecked> unchecked;

	Survey(Scope scope, Map<String, List<AMap<AString, ACell>>> objects, Set<String> covered, List<Unchecked> unchecked) {
		this.scope = scope;
		this.objects = objects;
		this.covered = covered;
		this.unchecked = List.copyOf(unchecked);
	}

	Scope scope() {
		return scope;
	}

	/** The objects of {@code part} that were read, in no particular order. */
	List<AMap<AString, ACell>> of(Part part) {
		return objects.getOrDefault(part.kind(), List.of());
	}

	/** Whether every object of {@code part} in {@code namespace} (null for a cluster-wide kind) was read. */
	boolean covers(Part part, String namespace) {
		return covered.contains(part.kind() + "/") || (namespace != null && covered.contains(part.kind() + "/" + namespace));
	}

	/** Whether any list of {@code part} was read, whole or not. */
	boolean wasRead(Part part) {
		return objects.containsKey(part.kind()) || covered.stream().anyMatch(c -> c.startsWith(part.kind() + "/"));
	}

	List<Unchecked> unchecked() {
		return unchecked;
	}

	/** {@code result} with {@code unchecked}, when there is anything to say there. */
	AMap<AString, ACell> addUnchecked(AMap<AString, ACell> result) {
		if (unchecked.isEmpty()) return result;
		AVector<ACell> v = Vectors.empty();
		for (Unchecked u : unchecked) {
			v = v.conj(Maps.of(KubeFields.WHAT, Strings.create(u.what()), KubeFields.WHY, Strings.create(u.why())));
		}
		return result.assoc(KubeFields.UNCHECKED, v);
	}

	/** What one list read found: its objects, or why it could not be read. */
	private record Listed(Part part, String namespace, List<AMap<AString, ACell>> items, boolean cut, CoviaException failure) {}

	/**
	 * Reads every part the scope includes from {@code c} as {@code ctx}. The
	 * caller has already authorised the scope.
	 *
	 * @throws CoviaException the first failure, when no list could be read at all
	 */
	static Survey read(RequestContext ctx, KubeClient c, ResourceCatalog catalog, Scope scope) {
		String cluster = c.spec.name();
		List<Unchecked> unchecked = new ArrayList<>();
		List<Supplier<Listed>> reads = new ArrayList<>();
		for (Part part : PARTS) {
			ResourceType type = catalog.served(part.kind(), part.group());
			if (part == NODES || part == NAMESPACES || part == STORAGE_CLASSES) {
				// Nodes and namespaces are part of a whole-cluster scope; storage classes support judging claims
				if (part != STORAGE_CLASSES && scope.named()) continue;
				if (scope.clusterRefusal() != null) {
					unchecked.add(new Unchecked(part.plural(), scope.clusterRefusal()));
					continue;
				}
			}
			if (type == null) {
				unchecked.add(new Unchecked(part.plural(), NOT_SERVED.formatted(cluster, part.kind())));
			} else if (!type.namespaced()) {
				reads.add(() -> readList(ctx, c, part, type, null));
			} else {
				for (String ns : scope.namespaces()) reads.add(() -> readList(ctx, c, part, type, ns));
			}
		}

		Map<String, List<AMap<AString, ACell>>> objects = new LinkedHashMap<>();
		Set<String> covered = new HashSet<>();
		CoviaException first = null;
		for (Listed l : Reads.all(reads)) {
			String where = l.namespace() == null ? l.part().plural() : IN_NAMESPACE.formatted(l.part().plural(), l.namespace());
			if (l.failure() != null) {
				if (first == null) first = l.failure();
				unchecked.add(new Unchecked(where, l.failure().getMessage()));
				continue;
			}
			objects.computeIfAbsent(l.part().kind(), k -> new ArrayList<>()).addAll(l.items());
			if (l.cut()) {
				unchecked.add(new Unchecked(where, CUT_SHORT.formatted(MAX_OBJECTS, l.part().plural(), MAX_OBJECTS)));
			} else {
				covered.add(l.part().kind() + "/" + (l.namespace() == null ? "" : l.namespace()));
			}
		}
		if (objects.isEmpty() && first != null) throw first;
		return new Survey(scope, objects, covered, unchecked);
	}

	/** One kind in one namespace (or the whole cluster), up to {@link #MAX_OBJECTS}. */
	private static Listed readList(RequestContext ctx, KubeClient c, Part part, ResourceType type, String namespace) {
		try {
			// One more than is kept tells a list that was cut from one that ended there
			List<AMap<AString, ACell>> items = c.listAll(ctx, type, namespace, part == EVENTS ? "type=Warning" : null,
				part == REPLICA_SETS ? METADATA_TYPE : null, MAX_OBJECTS + 1);
			boolean cut = items.size() > MAX_OBJECTS;
			return new Listed(part, namespace, cut ? items.subList(0, MAX_OBJECTS) : items, cut, null);
		} catch (CoviaException e) {
			return new Listed(part, namespace, List.of(), false, e);
		}
	}
}
