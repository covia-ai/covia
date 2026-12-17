package covia.adapter.kubernetes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.lang.RT;
import covia.exception.CoviaException;
import covia.venue.RequestContext;
import io.kubernetes.client.openapi.Pair;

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

	/** Objects asked for in one page of a list. */
	static final int PAGE = 500;
	/** Most objects of one kind read from one namespace, or from the whole cluster. */
	static final int MAX_OBJECTS = 5000;
	/** Most lists read at once from one cluster. */
	static final int CONCURRENT_READS = 8;
	/** Only the metadata of each object, for kinds the survey reads only to follow ownership. */
	static final String METADATA_TYPE = "application/json;as=PartialObjectMetadataList;g=meta.k8s.io;v=v1,application/json";

	/**
	 * Where a survey reads.
	 *
	 * @param namespaces       Namespaces read one by one; a single null entry reads every namespace at once
	 * @param wholeCluster     Whether the scope is the whole cluster, nodes and namespaces included
	 * @param requested        Whether the caller named the one namespace read
	 * @param clusterRefusal   Why cluster-wide kinds may not be read, or null when they may
	 */
	record Scope(List<String> namespaces, boolean wholeCluster, boolean requested, String clusterRefusal) {

		static Scope cluster() {
			return new Scope(Collections.singletonList(null), true, false, null);
		}

		static Scope namespace(String namespace, String clusterRefusal) {
			return new Scope(List.of(namespace), false, true, clusterRefusal);
		}

		static Scope namespaces(List<String> namespaces, String clusterRefusal) {
			return new Scope(List.copyOf(namespaces), false, false, clusterRefusal);
		}
	}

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

	List<Unchecked> unchecked() {
		return unchecked;
	}

	/** What one list read found: its objects, or why it could not be read. */
	private record Listed(Part part, String namespace, List<AMap<AString, ACell>> items, boolean cut, CoviaException failure) {}

	/**
	 * Reads every part the scope includes from {@code c} as {@code ctx}, a few
	 * lists at a time. The caller has already authorised the scope.
	 *
	 * @throws CoviaException the first failure, when no list could be read at all
	 */
	static Survey read(RequestContext ctx, KubeClient c, ResourceCatalog catalog, Scope scope) {
		String cluster = c.spec.name();
		List<Unchecked> unchecked = new ArrayList<>();
		record Task(Part part, ResourceType type, String namespace) {}
		List<Task> tasks = new ArrayList<>();
		for (Part part : PARTS) {
			ResourceType type = catalog.served(part.kind(), part.group());
			boolean clusterKind = part == NODES || part == NAMESPACES || part == STORAGE_CLASSES;
			if (clusterKind) {
				// Nodes and namespaces are part of a whole-cluster scope; storage classes support judging claims
				boolean inScope = part == STORAGE_CLASSES || scope.wholeCluster();
				if (!inScope && scope.requested()) continue;
				if (scope.clusterRefusal() != null) {
					unchecked.add(new Unchecked(part.plural(), scope.clusterRefusal()));
					continue;
				}
			}
			if (type == null) {
				unchecked.add(new Unchecked(part.plural(), NOT_SERVED.formatted(cluster, part.kind())));
				continue;
			}
			if (!type.namespaced()) {
				tasks.add(new Task(part, type, null));
			} else {
				for (String ns : scope.namespaces()) tasks.add(new Task(part, type, ns));
			}
		}

		List<Listed> results = new ArrayList<>();
		Semaphore permits = new Semaphore(CONCURRENT_READS);
		try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Listed>> futures = new ArrayList<>();
			for (Task t : tasks) {
				futures.add(exec.submit(() -> {
					permits.acquire();
					try {
						return list(ctx, c, t.part(), t.type(), t.namespace());
					} finally {
						permits.release();
					}
				}));
			}
			for (Future<Listed> f : futures) results.add(f.get());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while surveying cluster '" + cluster + "'", e);
		} catch (ExecutionException e) {
			// Only a fault reaches here: a cluster's refusal is a result of its list
			if (e.getCause() instanceof RuntimeException re) throw re;
			throw new IllegalStateException("Survey of cluster '" + cluster + "' failed", e.getCause());
		}

		Map<String, List<AMap<AString, ACell>>> objects = new LinkedHashMap<>();
		Set<String> covered = new HashSet<>();
		CoviaException first = null;
		boolean anyRead = false;
		for (Listed l : results) {
			String where = l.namespace() == null ? l.part().plural() : IN_NAMESPACE.formatted(l.part().plural(), l.namespace());
			if (l.failure() != null) {
				if (first == null) first = l.failure();
				unchecked.add(new Unchecked(where, l.failure().getMessage()));
				continue;
			}
			anyRead = true;
			objects.computeIfAbsent(l.part().kind(), k -> new ArrayList<>()).addAll(l.items());
			if (l.cut()) {
				unchecked.add(new Unchecked(where, CUT_SHORT.formatted(MAX_OBJECTS, l.part().plural(), MAX_OBJECTS)));
			} else {
				covered.add(l.part().kind() + "/" + (l.namespace() == null ? "" : l.namespace()));
			}
		}
		if (!anyRead && first != null) throw first;
		return new Survey(scope, objects, covered, unchecked);
	}

	/** One kind in one namespace (or the whole cluster), page by page, up to {@link #MAX_OBJECTS}. */
	private static Listed list(RequestContext ctx, KubeClient c, Part part, ResourceType type, String namespace) {
		String action = "list " + type.plural() + (namespace != null ? " in namespace \"" + namespace + "\""
			: type.namespaced() ? " in any namespace" : "");
		String accept = part == REPLICA_SETS ? METADATA_TYPE : null;
		String fieldSelector = part == EVENTS ? "type=Warning" : null;
		List<AMap<AString, ACell>> items = new ArrayList<>();
		String next = null;
		try {
			do {
				List<Pair> query = KubeClient.query("fieldSelector", fieldSelector, "limit", Integer.toString(PAGE), "continue", next);
				ACell page = c.getJson(ctx, type.collectionPath(namespace), query, accept, action);
				AVector<ACell> found = RT.ensureVector(RT.getIn(page, KubeFields.ITEMS));
				if (found != null) for (long i = 0; i < found.count(); i++) {
					AMap<AString, ACell> item = RT.castMap(found.get(i));
					if (item == null) continue;
					if (items.size() == MAX_OBJECTS) return new Listed(part, namespace, items, true, null);
					items.add(item);
				}
				next = Manifests.str(RT.getIn(page, KubeFields.METADATA, KubeFields.CONTINUE));
			} while (next != null);
		} catch (CoviaException e) {
			return new Listed(part, namespace, List.of(), false, e);
		}
		return new Listed(part, namespace, items, false, null);
	}
}
