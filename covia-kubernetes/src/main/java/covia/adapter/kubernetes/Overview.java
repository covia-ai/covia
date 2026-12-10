package covia.adapter.kubernetes;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import io.kubernetes.client.custom.Quantity;
import io.kubernetes.client.custom.QuantityFormatException;

/**
 * What a cluster looks like, from one {@link Survey}, for an agent that has
 * not seen it before: its nodes, what each namespace runs, the API groups
 * installed beyond Kubernetes' own, which tools write its workloads, its
 * storage classes, and how many problems {@link Health} finds.
 */
final class Overview {
	private Overview() {}

	/** API groups Kubernetes itself serves; any other group is an extension someone installed. */
	static final Set<String> BUILT_IN_GROUPS = Set.of("", "apps", "batch", "autoscaling", "policy",
		"admissionregistration.k8s.io", "apiextensions.k8s.io", "apiregistration.k8s.io", "authentication.k8s.io",
		"authorization.k8s.io", "certificates.k8s.io", "coordination.k8s.io", "discovery.k8s.io", "events.k8s.io",
		"flowcontrol.apiserver.k8s.io", "internal.apiserver.k8s.io", "networking.k8s.io", "node.k8s.io",
		"rbac.authorization.k8s.io", "resource.k8s.io", "scheduling.k8s.io", "storage.k8s.io", "storagemigration.k8s.io");

	/** Field managers that are Kubernetes' own controllers, left out of {@code managers}. */
	static final Set<String> CONTROL_PLANE_MANAGERS = Set.of("kube-controller-manager", "kube-scheduler", "kubelet", "kube-apiserver");

	static final int MAX_EXTENSION_GROUPS = 100;
	static final int MAX_KINDS_SHOWN = 10;
	static final String ROLE_LABEL_PREFIX = "node-role.kubernetes.io/";
	static final String NO_ROLE = "<none>";

	static final List<String> NAMESPACE_COLUMNS = List.of("NAMESPACE", "DEPLOYMENTS", "STATEFULSETS", "DAEMONSETS",
		"JOBS", "CRONJOBS", "PODS", "SERVICES", "INGRESSES", "CLAIMS", "PROBLEMS");
	/** The parts counted in each namespace's row, in column order after the name. */
	private static final List<Survey.Part> COUNTED = List.of(Survey.DEPLOYMENTS, Survey.STATEFUL_SETS, Survey.DAEMON_SETS,
		Survey.JOBS, Survey.CRON_JOBS, Survey.PODS, Survey.SERVICES, Survey.INGRESSES, Survey.CLAIMS);

	public static final String NOTE_PROBLEMS = "%d problems and %d in progress; use kubernetes:health for the details.";
	public static final String NOTE_HEALTHY = "No problems found.";
	public static final String NOTE_UNCHECKED = " Some objects could not be read; see unchecked.";
	public static final String NOTE_MORE_GROUPS = " Showing %d of %d extension API groups; use kubernetes:resources to see the rest.";

	/** The overview's fields after the cluster's name and the scope. */
	static AMap<AString, ACell> render(Survey survey, Health.Report report, ResourceCatalog catalog) {
		AMap<AString, ACell> result = Maps.empty();
		if (!survey.of(Survey.NODES).isEmpty() || survey.covers(Survey.NODES, null)) {
			result = result.assoc(KubeFields.NODES, nodes(survey.of(Survey.NODES)));
		}
		result = result.assoc(KubeFields.NAMESPACES, namespaces(survey, report));
		List<Map.Entry<String, List<String>>> groups = extensions(catalog);
		AVector<ACell> ext = Vectors.empty();
		for (var g : groups.subList(0, Math.min(MAX_EXTENSION_GROUPS, groups.size()))) {
			List<String> kinds = g.getValue();
			AMap<AString, ACell> entry = Maps.of(KubeFields.GROUP, Strings.create(g.getKey()),
				KubeFields.KINDS, strings(kinds.subList(0, Math.min(MAX_KINDS_SHOWN, kinds.size()))));
			if (kinds.size() > MAX_KINDS_SHOWN) entry = entry.assoc(KubeFields.MORE, CVMLong.create(kinds.size() - MAX_KINDS_SHOWN));
			ext = ext.conj(entry);
		}
		result = result.assoc(KubeFields.EXTENSIONS, ext);
		result = result.assoc(KubeFields.MANAGERS, managers(survey));
		if (survey.covers(Survey.STORAGE_CLASSES, null)) result = result.assoc(KubeFields.STORAGE_CLASSES, storageClasses(survey));
		long problems = report.at(Health.Level.PROBLEM).size();
		long inProgress = report.at(Health.Level.IN_PROGRESS).size();
		result = result.assoc(KubeFields.PROBLEMS, CVMLong.create(problems)).assoc(KubeFields.IN_PROGRESS, CVMLong.create(inProgress));
		String note = problems + inProgress == 0 ? NOTE_HEALTHY : NOTE_PROBLEMS.formatted(problems, inProgress);
		if (groups.size() > MAX_EXTENSION_GROUPS) note += NOTE_MORE_GROUPS.formatted(MAX_EXTENSION_GROUPS, groups.size());
		if (!survey.unchecked().isEmpty()) note += NOTE_UNCHECKED;
		return result.assoc(KubeFields.NOTE, Strings.create(note));
	}

	static AMap<AString, ACell> nodes(List<AMap<AString, ACell>> nodes) {
		long ready = 0;
		long cordoned = 0;
		Map<String, Long> roles = new TreeMap<>();
		Set<String> kubelets = new TreeSet<>();
		BigDecimal cpu = BigDecimal.ZERO;
		BigDecimal memory = BigDecimal.ZERO;
		for (AMap<AString, ACell> n : nodes) {
			if ("True".equals(Readiness.str(Readiness.conditionOf(n, "Ready"), "status"))) ready++;
			if (Readiness.at(n, "spec", "unschedulable") instanceof CVMBool b && b.booleanValue()) cordoned++;
			List<String> own = new ArrayList<>();
			AMap<AString, ACell> labels = RT.castMap(Readiness.at(n, "metadata", "labels"));
			if (labels != null) for (long i = 0; i < labels.count(); i++) {
				String label = String.valueOf(labels.entryAt(i).getKey());
				if (label.startsWith(ROLE_LABEL_PREFIX) && label.length() > ROLE_LABEL_PREFIX.length()) {
					own.add(label.substring(ROLE_LABEL_PREFIX.length()));
				}
			}
			if (own.isEmpty()) own.add(NO_ROLE);
			for (String r : own) roles.merge(r, 1L, Long::sum);
			String kubelet = Readiness.str(n, "status", "nodeInfo", "kubeletVersion");
			if (kubelet != null) kubelets.add(kubelet);
			cpu = cpu.add(quantity(Readiness.str(n, "status", "allocatable", "cpu")));
			memory = memory.add(quantity(Readiness.str(n, "status", "allocatable", "memory")));
		}
		AMap<AString, ACell> roleCounts = Maps.empty();
		for (var r : roles.entrySet()) roleCounts = roleCounts.assoc(Strings.create(r.getKey()), CVMLong.create(r.getValue()));
		return Maps.of(
			KubeFields.COUNT, CVMLong.create(nodes.size()),
			KubeFields.READY, CVMLong.create(ready),
			KubeFields.CORDONED, CVMLong.create(cordoned),
			KubeFields.ROLES, roleCounts,
			KubeFields.CPU, Strings.create(cpu.setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()),
			KubeFields.MEMORY, Strings.create(gibibytes(memory)),
			KubeFields.KUBELET_VERSIONS, strings(new ArrayList<>(kubelets)));
	}

	/** A Kubernetes quantity ({@code 3800m}, {@code 16302012Ki}) as a number; zero when absent or unreadable. */
	static BigDecimal quantity(String text) {
		if (text == null) return BigDecimal.ZERO;
		try {
			return Quantity.fromString(text).getNumber();
		} catch (QuantityFormatException | NumberFormatException e) {
			return BigDecimal.ZERO;
		}
	}

	private static final BigDecimal GIBIBYTE = BigDecimal.valueOf(1L << 30);

	/** Bytes as gibibytes to one decimal place, as {@code 62.8Gi}. */
	static String gibibytes(BigDecimal bytes) {
		return bytes.divide(GIBIBYTE, 1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "Gi";
	}

	/** One row per namespace: how many of each kind it holds (null where they could not be read) and its problems. */
	private static AMap<AString, ACell> namespaces(Survey survey, Health.Report report) {
		Set<String> names = new TreeSet<>();
		for (AMap<AString, ACell> ns : survey.of(Survey.NAMESPACES)) names.add(Readiness.str(ns, "metadata", "name"));
		for (String ns : survey.scope().namespaces()) if (ns != null) names.add(ns);
		Map<String, Map<String, Long>> counts = new HashMap<>();
		for (Survey.Part part : COUNTED) {
			for (AMap<AString, ACell> o : survey.of(part)) {
				String ns = Readiness.str(o, "metadata", "namespace");
				if (ns == null) continue;
				names.add(ns);
				counts.computeIfAbsent(ns, k -> new HashMap<>()).merge(part.kind(), 1L, Long::sum);
			}
		}
		Map<String, Long> problems = new HashMap<>();
		for (Health.Finding f : report.at(Health.Level.PROBLEM)) {
			if (f.namespace() != null) problems.merge(f.namespace(), 1L, Long::sum);
		}
		AVector<ACell> rows = Vectors.empty();
		for (String ns : names) {
			AVector<ACell> row = Vectors.of(Strings.create(ns));
			Map<String, Long> c = counts.getOrDefault(ns, Map.of());
			for (Survey.Part part : COUNTED) {
				row = row.conj(survey.covers(part, ns) || c.containsKey(part.kind()) ? CVMLong.create(c.getOrDefault(part.kind(), 0L)) : null);
			}
			rows = rows.conj(row.conj(CVMLong.create(problems.getOrDefault(ns, 0L))));
		}
		return Maps.of(KubeFields.COLUMNS, strings(NAMESPACE_COLUMNS), KubeFields.ROWS, rows);
	}

	/** Each API group beyond Kubernetes' own with its kinds, by group name. */
	static List<Map.Entry<String, List<String>>> extensions(ResourceCatalog catalog) {
		Map<String, Set<String>> groups = new TreeMap<>();
		for (ResourceType t : catalog.types()) {
			if (BUILT_IN_GROUPS.contains(t.group())) continue;
			groups.computeIfAbsent(t.group(), k -> new TreeSet<>()).add(t.kind());
		}
		List<Map.Entry<String, List<String>>> out = new ArrayList<>();
		for (var g : groups.entrySet()) out.add(Map.entry(g.getKey(), List.copyOf(g.getValue())));
		return out;
	}

	/**
	 * How many workloads each field manager writes, from the cluster's own
	 * record of who owns each field: changes to the object itself, not to its
	 * status or scale, by any manager but Kubernetes' own controllers.
	 */
	static AMap<AString, ACell> managers(Survey survey) {
		Map<String, Long> counts = new TreeMap<>();
		for (Survey.Part part : List.of(Survey.DEPLOYMENTS, Survey.STATEFUL_SETS, Survey.DAEMON_SETS, Survey.CRON_JOBS)) {
			for (AMap<AString, ACell> o : survey.of(part)) {
				Set<String> seen = new HashSet<>();
				AVector<ACell> fields = RT.ensureVector(Readiness.at(o, "metadata", "managedFields"));
				if (fields != null) for (long i = 0; i < fields.count(); i++) {
					ACell f = fields.get(i);
					String manager = Readiness.str(f, "manager");
					if (manager == null || Readiness.str(f, "subresource") != null || CONTROL_PLANE_MANAGERS.contains(manager)) continue;
					if (seen.add(manager)) counts.merge(manager, 1L, Long::sum);
				}
			}
		}
		AMap<AString, ACell> m = Maps.empty();
		for (var e : counts.entrySet()) m = m.assoc(Strings.create(e.getKey()), CVMLong.create(e.getValue()));
		return m;
	}

	private static AVector<ACell> storageClasses(Survey survey) {
		List<AMap<AString, ACell>> classes = new ArrayList<>(survey.of(Survey.STORAGE_CLASSES));
		classes.sort((a, b) -> Readiness.str(a, "metadata", "name").compareTo(Readiness.str(b, "metadata", "name")));
		AVector<ACell> out = Vectors.empty();
		for (AMap<AString, ACell> c : classes) {
			String mode = Readiness.str(c, "volumeBindingMode");
			AMap<AString, ACell> entry = Maps.of(
				KubeFields.NAME, Strings.create(Readiness.str(c, "metadata", "name")),
				KubeFields.DEFAULT, CVMBool.create("true".equals(Readiness.str(c, "metadata", "annotations", Health.DEFAULT_CLASS_ANNOTATION))),
				KubeFields.BINDING_MODE, Strings.create(mode == null ? "Immediate" : mode));
			String provisioner = Readiness.str(c, "provisioner");
			if (provisioner != null) entry = entry.assoc(KubeFields.PROVISIONER, Strings.create(provisioner));
			out = out.conj(entry);
		}
		return out;
	}

	private static AVector<ACell> strings(List<String> values) {
		AVector<ACell> v = Vectors.empty();
		for (String s : values) v = v.conj(Strings.create(s));
		return v;
	}
}
