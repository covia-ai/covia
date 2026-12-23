package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;

/** What an overview says a cluster looks like: nodes, namespaces, extensions, managers. */
class OverviewTest {

	private static AMap<AString, ACell> parse(String json) {
		return RT.castMap(JSON.parse(json));
	}

	private static Map<String, List<AMap<AString, ACell>>> byKind(String... objects) {
		Map<String, List<AMap<AString, ACell>>> m = new LinkedHashMap<>();
		for (String json : objects) {
			AMap<AString, ACell> o = parse(json);
			m.computeIfAbsent(String.valueOf(o.get(KubeFields.KIND)), k -> new ArrayList<>()).add(o);
		}
		return m;
	}

	private static int column(AVector<ACell> columns, String name) {
		for (int i = 0; i < columns.count(); i++) if (name.equals(columns.get(i).toString())) return i;
		throw new AssertionError("no column " + name);
	}

	private static ACell get(ACell cell, String key) {
		return RT.getIn(cell, Strings.create(key));
	}

	@Test
	void nodesAreSummedFromTheirAllocatableResources() {
		AMap<AString, ACell> summary = Overview.nodes(List.of(
			parse("""
				{"metadata":{"name":"cp","labels":{"node-role.kubernetes.io/control-plane":""}},
				 "status":{"conditions":[{"type":"Ready","status":"True"}],"allocatable":{"cpu":"3800m","memory":"16Gi"},
				 "nodeInfo":{"kubeletVersion":"v1.31.2"}}}"""),
			parse("""
				{"metadata":{"name":"w1"},"spec":{"unschedulable":true},
				 "status":{"conditions":[{"type":"Ready","status":"False"}],"allocatable":{"cpu":"4","memory":"8388608Ki"},
				 "nodeInfo":{"kubeletVersion":"v1.31.2"}}}""")), null);
		assertEquals(CVMLong.create(2), get(summary, "count"));
		assertEquals(CVMLong.create(1), get(summary, "ready"));
		assertEquals(CVMLong.create(1), get(summary, "cordoned"));
		assertEquals(CVMLong.create(1), RT.getIn(summary, KubeFields.ROLES, Strings.create("control-plane")));
		assertEquals(CVMLong.create(1), RT.getIn(summary, KubeFields.ROLES, Strings.create(Overview.NO_ROLE)));
		assertEquals("7.8", get(summary, "cpu").toString());
		assertEquals("24Gi", get(summary, "memory").toString());
		assertEquals(1, RT.ensureVector(get(summary, "kubeletVersions")).count());
		assertFalse(summary.containsKey(KubeFields.CPU_REQUESTED), "pods that were not all read cannot be summed");
	}

	@Test
	void whatPodsAskOfTheNodesCountsOnlyThoseHoldingAPlace() {
		String requests = """
			{"metadata":{"name":"%s"},"spec":{%s"containers":[{"resources":{"requests":{"cpu":"500m","memory":"1Gi"}}}]},
			 "status":{"phase":"%s"}}""";
		AMap<AString, ACell> summary = Overview.nodes(List.of(), List.of(
			parse(requests.formatted("running", "\"nodeName\":\"w1\",", "Running")),
			parse(requests.formatted("finished", "\"nodeName\":\"w1\",", "Succeeded")),
			parse(requests.formatted("unplaced", "", "Pending"))));
		assertEquals("0.5", get(summary, "cpuRequested").toString());
		assertEquals("1Gi", get(summary, "memoryRequested").toString());
	}

	@Test
	void aPodAsksForTheMostItNeedsAtOnce() {
		// A sidecar (0.1) starts first, then the init container (1) beside it; the containers (0.2 + 0.3) run with the sidecar
		String spec = """
			{"spec":{"overhead":{"cpu":"50m"},%s
			 "initContainers":[{"restartPolicy":"Always","resources":{"requests":{"cpu":"100m"}}},{"resources":{"requests":{"cpu":"%s"}}}],
			 "containers":[{"resources":{"requests":{"cpu":"200m"}}},{"resources":{"requests":{"cpu":"300m"}}},{}]}}""";
		assertEquals(0, new BigDecimal("1.15").compareTo(Overview.request(parse(spec.formatted("", "1")), "cpu")), "initialising needs most");
		assertEquals(0, new BigDecimal("0.65").compareTo(Overview.request(parse(spec.formatted("", "200m")), "cpu")), "running needs most");
		assertEquals(0, new BigDecimal("2.05").compareTo(Overview.request(
			parse(spec.formatted("\"resources\":{\"requests\":{\"cpu\":\"2\"}},", "1")), "cpu")), "a request on the pod replaces its containers'");
	}

	@Test
	void extensionsAreTheGroupsBeyondKubernetesOwn() {
		ResourceCatalog catalog = new ResourceCatalog(List.of(
			new ResourceType("apps", "v1", "Deployment", "deployments", "deployment", List.of(), true, true),
			new ResourceType("cert-manager.io", "v1", "Issuer", "issuers", "issuer", List.of(), true, false),
			new ResourceType("cert-manager.io", "v1", "Certificate", "certificates", "certificate", List.of(), true, false),
			new ResourceType("metrics.k8s.io", "v1beta1", "NodeMetrics", "nodes", "", List.of(), false, false)));
		List<Map.Entry<String, List<String>>> groups = Overview.extensions(catalog);
		assertEquals(List.of(Map.entry("cert-manager.io", List.of("Certificate", "Issuer")),
			Map.entry("metrics.k8s.io", List.of("NodeMetrics"))), groups,
			"metrics-server's group is an extension although it ends in k8s.io");
	}

	@Test
	void managersAreWhoWritesEachWorkload() {
		Survey survey = new Survey(Scope.cluster(), byKind("""
			{"kind":"Deployment","metadata":{"name":"web","namespace":"shop","managedFields":[
			  {"manager":"helm","operation":"Update"},{"manager":"kube-controller-manager","operation":"Update"},
			  {"manager":"helm","operation":"Update","subresource":"scale"},{"manager":"autoscaler","operation":"Update","subresource":"scale"}]}}""",
			"""
			{"kind":"StatefulSet","metadata":{"name":"db","namespace":"shop","managedFields":[{"manager":"argocd-controller","operation":"Apply"}]}}""",
			"""
			{"kind":"Deployment","metadata":{"name":"api","namespace":"shop","managedFields":[{"manager":"helm","operation":"Update"}]}}"""),
			Set.of(), List.of());
		AMap<AString, ACell> managers = Overview.managers(survey);
		assertEquals(CVMLong.create(2), managers.get(Strings.create("helm")));
		assertEquals(CVMLong.create(1), managers.get(Strings.create("argocd-controller")));
		assertEquals(2, managers.count(), "neither Kubernetes' own controllers nor a scale writer: " + managers);
	}

	@Test
	void theNamespaceTableCountsWhatWasReadAndMarksWhatWasNot() {
		// Pods in kitchen could not be read, so the table cannot say how many there are
		Survey survey = new Survey(Scope.namespaces(List.of("kitchen", "shop"), "limited"),
			byKind("""
				{"kind":"Pod","metadata":{"name":"web-1","namespace":"shop"},"status":{"phase":"Failed","reason":"Evicted"}}""",
				"""
				{"kind":"Deployment","metadata":{"name":"cook","namespace":"kitchen","generation":1},"spec":{"replicas":1},
				 "status":{"observedGeneration":1,"replicas":1,"updatedReplicas":1,"availableReplicas":1}}"""),
			Set.of("Pod/shop", "Deployment/shop", "Deployment/kitchen"),
			List.of(new Survey.Unchecked("pods in namespace \"kitchen\"", "refused")));
		Health.Report report = Health.judge(survey, Instant.parse("2026-06-01T12:00:00Z").toEpochMilli(), 3600);
		AMap<AString, ACell> result = Overview.render(survey, report,
			new ResourceCatalog(List.of(new ResourceType("", "v1", "Pod", "pods", "pod", List.of(), true, false))));
		AVector<ACell> columns = RT.ensureVector(RT.getIn(result, KubeFields.NAMESPACES, KubeFields.COLUMNS));
		AVector<ACell> rows = RT.ensureVector(RT.getIn(result, KubeFields.NAMESPACES, KubeFields.ROWS));
		int pods = column(columns, "PODS");
		int deployments = column(columns, "DEPLOYMENTS");
		int problems = column(columns, "PROBLEMS");
		AVector<ACell> kitchen = RT.ensureVector(rows.get(0));
		AVector<ACell> shop = RT.ensureVector(rows.get(1));
		assertEquals("kitchen", kitchen.get(0).toString());
		assertNull(kitchen.get(pods), "not read, so not zero");
		assertEquals(CVMLong.create(1), kitchen.get(deployments));
		assertEquals(CVMLong.create(1), shop.get(pods));
		assertEquals(CVMLong.create(0), shop.get(deployments));
		assertEquals(CVMLong.create(1), shop.get(problems), "the evicted pod");
		assertEquals(CVMLong.create(1), result.get(KubeFields.PROBLEMS));
		assertNull(result.get(KubeFields.NODES), "nodes were not read");
		assertTrue(result.get(KubeFields.NOTE).toString().endsWith(Overview.NOTE_UNCHECKED), result.get(KubeFields.NOTE).toString());
	}
}
