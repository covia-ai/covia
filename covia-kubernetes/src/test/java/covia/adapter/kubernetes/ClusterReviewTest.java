package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import convex.auth.ucan.Capability;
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
import covia.api.Abilities;
import covia.exception.AuthException;
import covia.exception.ForbiddenException;
import covia.exception.InvalidInputException;
import covia.grid.Job;
import covia.grid.Status;
import covia.test.IntegrationTest;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * {@code kubernetes:overview} and {@code kubernetes:health} against a venue
 * engine and a fake cluster of their own: what each covers for its caller,
 * reading lists page by page, and what they say they could not read.
 */
@IntegrationTest
class ClusterReviewTest {

	private static final AString OWNER = Strings.create("did:test:kubernetes:reviewer");
	private static final AString OTHER = Strings.create("did:test:kubernetes:stranger");
	private static final RequestContext OWNER_CTX = RequestContext.of(OWNER);
	private static final RequestContext OTHER_CTX = RequestContext.of(OTHER);
	/** More pods in one namespace than one page of a list holds. */
	private static final int CROWD = KubeClient.PAGE + 1;

	@TempDir static Path dir;
	private static FakeKubernetes fake;
	private static Engine engine;
	private static KubernetesAdapter adapter;

	@BeforeAll
	static void boot() throws Exception {
		fake = new FakeKubernetes();
		Path config = fake.kubeconfig(dir, "review.yaml", FakeKubernetes.TOKEN, "shop");
		AMap<AString, ACell> clusters = Maps.of(
			"ops", Maps.of("kubeconfig", config.toString(), "user", OWNER.toString()),
			"fenced", Maps.of("kubeconfig", config.toString(), "user", OWNER.toString(),
				"namespaces", Vectors.of("shop", FakeKubernetes.LOCKED_NAMESPACE)));
		engine = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ADAPTERS, Maps.of(Strings.create(KubernetesAdapter.NAME), Maps.of(KubernetesAdapter.K_CLUSTERS, clusters))));
		adapter = new KubernetesAdapter();
		engine.registerAdapter(adapter);
		Engine.addDemoAssets(engine);
		String aMinuteAgo = Instant.ofEpochMilli(engine.currentTimestamp().longValue() - 60_000).toString();

		fake.put("""
			{"apiVersion":"v1","kind":"Node","metadata":{"name":"node-1","labels":{"node-role.kubernetes.io/control-plane":""}},
			 "status":{"conditions":[{"type":"Ready","status":"True"}],"allocatable":{"cpu":"2","memory":"4Gi"},
			 "nodeInfo":{"kubeletVersion":"v1.35.0"}}}""");
		fake.put("""
			{"apiVersion":"v1","kind":"Node","metadata":{"name":"node-2"},
			 "status":{"conditions":[{"type":"Ready","status":"True"},{"type":"DiskPressure","status":"True"}],
			 "allocatable":{"cpu":"2","memory":"4Gi"},"nodeInfo":{"kubeletVersion":"v1.35.0"}}}""");
		for (String ns : List.of("shop", "kitchen", "crowd", FakeKubernetes.LOCKED_NAMESPACE)) {
			fake.put("{\"apiVersion\":\"v1\",\"kind\":\"Namespace\",\"metadata\":{\"name\":\"" + ns + "\"}}");
		}
		fake.put("""
			{"apiVersion":"storage.k8s.io/v1","kind":"StorageClass","provisioner":"rancher.io/local-path",
			 "metadata":{"name":"standard","annotations":{"storageclass.kubernetes.io/is-default-class":"true"}},
			 "volumeBindingMode":"WaitForFirstConsumer"}""");

		// shop: a healthy Deployment that Helm installed, and a certificate
		fake.put("""
			{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","namespace":"shop","generation":1,
			 "managedFields":[{"manager":"helm","operation":"Update"}]},
			 "spec":{"replicas":1},"status":{"observedGeneration":1,"replicas":1,"updatedReplicas":1,"availableReplicas":1}}""");
		fake.put("""
			{"apiVersion":"apps/v1","kind":"ReplicaSet","metadata":{"name":"web-5d8f","namespace":"shop",
			 "ownerReferences":[{"kind":"Deployment","name":"web","controller":true}]}}""");
		fake.put(pod("shop", "web-5d8f-a", "web-5d8f", true));
		fake.put("""
			{"apiVersion":"cert-manager.io/v1","kind":"Certificate","metadata":{"name":"site","namespace":"shop"}}""");

		// kitchen: a Deployment whose one pod crash-loops, and the cluster's warning about it
		fake.put("""
			{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"cook","namespace":"kitchen","generation":1},
			 "spec":{"replicas":1},"status":{"observedGeneration":1,"replicas":1,"updatedReplicas":1,"availableReplicas":0}}""");
		fake.put("""
			{"apiVersion":"apps/v1","kind":"ReplicaSet","metadata":{"name":"cook-77","namespace":"kitchen",
			 "ownerReferences":[{"kind":"Deployment","name":"cook","controller":true}]}}""");
		fake.put(pod("kitchen", "cook-77-a", "cook-77", false));
		fake.put("""
			{"apiVersion":"v1","kind":"Event","type":"Warning","reason":"BackOff","count":7,"lastTimestamp":"%s",
			 "message":"Back-off restarting failed container","metadata":{"name":"cook-77-a.1","namespace":"kitchen"},
			 "involvedObject":{"kind":"Pod","namespace":"kitchen","name":"cook-77-a"}}""".formatted(aMinuteAgo));

		// crowd: more healthy pods than one page; locked: a namespace the venue's account may not read
		for (int i = 0; i < CROWD; i++) fake.put(pod("crowd", "member-" + i, null, true));
		fake.put(pod(FakeKubernetes.LOCKED_NAMESPACE, "vault-0", null, true));
	}

	@AfterAll
	static void shutdown() {
		engine.close();
		fake.close();
	}

	private static String pod(String ns, String name, String replicaSet, boolean healthy) {
		String owner = replicaSet == null ? "" : ",\"ownerReferences\":[{\"kind\":\"ReplicaSet\",\"name\":\"" + replicaSet + "\",\"controller\":true}]";
		String status = healthy
			? "{\"phase\":\"Running\",\"conditions\":[{\"type\":\"Ready\",\"status\":\"True\"}],"
				+ "\"containerStatuses\":[{\"name\":\"app\",\"ready\":true,\"state\":{\"running\":{}}}]}"
			: "{\"phase\":\"Running\",\"conditions\":[{\"type\":\"Ready\",\"status\":\"False\"}],"
				+ "\"containerStatuses\":[{\"name\":\"app\",\"ready\":false,\"restartCount\":7,"
				+ "\"state\":{\"waiting\":{\"reason\":\"CrashLoopBackOff\"}}}]}";
		return "{\"apiVersion\":\"v1\",\"kind\":\"Pod\",\"metadata\":{\"name\":\"" + name + "\",\"namespace\":\"" + ns + "\"" + owner
			+ "},\"status\":" + status + "}";
	}

	private static AMap<AString, ACell> in(Object... kv) {
		return Maps.of(kv);
	}

	private static String str(ACell cell, String... path) {
		ACell v = cell;
		for (String p : path) v = RT.getIn(v, Strings.create(p));
		return v == null ? null : v.toString();
	}

	private static List<String> named(ACell result, String field) {
		List<String> out = new ArrayList<>();
		AVector<ACell> v = RT.ensureVector(RT.getIn(result, Strings.create(field)));
		if (v != null) for (long i = 0; i < v.count(); i++) {
			ACell f = v.get(i);
			String ns = str(f, "namespace");
			out.add(str(f, "kind") + " " + (ns == null ? "" : ns + "/") + str(f, "name"));
		}
		return out;
	}

	private static List<String> unchecked(ACell result) {
		List<String> out = new ArrayList<>();
		AVector<ACell> v = RT.ensureVector(RT.getIn(result, KubeFields.UNCHECKED));
		if (v != null) for (long i = 0; i < v.count(); i++) out.add(str(v.get(i), "what"));
		return out;
	}

	@Test
	void theOverviewDescribesTheWholeClusterToItsOwner() {
		Job job = engine.jobs().invokeOperation("v/ops/kubernetes/overview", in("cluster", "ops"), OWNER_CTX);
		ACell result = job.awaitResult(30_000);
		assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
		assertEquals(CVMBool.TRUE, RT.getIn(result, KubeFields.ALL_NAMESPACES));
		assertEquals(FakeKubernetes.VERSION, str(result, "version"));
		assertEquals("2", str(result, "nodes", "count"));
		assertEquals("4", str(result, "nodes", "cpu"));
		assertEquals("1", str(result, "managers", "helm"), "Helm writes the web Deployment");
		assertTrue(str(result, "extensions").contains("cert-manager.io"), str(result, "extensions"));
		assertTrue(str(result, "storageClasses").contains("standard"), str(result, "storageClasses"));
		assertEquals("2", str(result, "problems"), "the crash-looping Deployment and the node under disk pressure");
		assertNull(RT.getIn(result, KubeFields.UNCHECKED), "everything was read");

		AVector<ACell> columns = RT.ensureVector(RT.getIn(result, KubeFields.NAMESPACES, KubeFields.COLUMNS));
		AVector<ACell> rows = RT.ensureVector(RT.getIn(result, KubeFields.NAMESPACES, KubeFields.ROWS));
		int pods = -1;
		for (int i = 0; i < columns.count(); i++) if ("PODS".equals(columns.get(i).toString())) pods = i;
		AVector<ACell> crowd = null;
		for (long i = 0; i < rows.count(); i++) {
			AVector<ACell> row = RT.ensureVector(rows.get(i));
			if ("crowd".equals(row.get(0).toString())) crowd = row;
		}
		assertEquals(CVMLong.create(CROWD), crowd.get(pods), "every page of the pod list was read");
		assertTrue(fake.requests().stream().anyMatch(r -> r.startsWith("GET /api/v1/pods?") && r.contains("continue=" + KubeClient.PAGE)));
	}

	@Test
	void healthFindsWhatIsWrongAcrossTheCluster() {
		ACell result = adapter.health(OWNER_CTX, in("cluster", "ops"));
		assertEquals(List.of("Node node-2", "Deployment kitchen/cook"), named(result, "problems"));
		assertTrue(named(result, "inProgress").isEmpty());
		assertTrue(str(result, "problems").contains("cook-77-a ("), "the pod that explains it");
		assertTrue(str(result, "warnings").contains("Pod kitchen/cook-77-a"), str(result, "warnings"));
		assertEquals(Long.toString(CROWD + 3), str(result, "checked", "pods"));
		assertEquals("1h", str(result, "since"));
		assertNull(RT.getIn(result, KubeFields.UNCHECKED));
	}

	@Test
	void aClusterLimitedToNamespacesIsReadOneByOneAndSaysWhatItCouldNot() {
		ACell result = adapter.health(OWNER_CTX, in("cluster", "fenced"));
		assertTrue(str(result, "namespaces").contains("shop"));
		List<String> unchecked = unchecked(result);
		assertTrue(unchecked.contains("nodes"), unchecked.toString());
		assertTrue(unchecked.contains(Survey.IN_NAMESPACE.formatted("pods", FakeKubernetes.LOCKED_NAMESPACE)), unchecked.toString());
		assertTrue(named(result, "problems").isEmpty(), "kitchen is outside the allow-list and nodes were not read");
		assertTrue(str(result, "note").contains(Health.NOTE_UNCHECKED.strip()), str(result, "note"));
	}

	@Test
	void aCallerWhoMayReadSomeNamespacesSurveysThoseAlone() {
		RequestContext twoNamespaces = OWNER_CTX.withCaps(Vectors.of(
			Capability.create(Abilities.OUTBOUND, Abilities.OUTBOUND_HTTP),
			Capability.create(Strings.create(OWNER + "/kubernetes/ops/shop"), KubernetesAdapter.ABILITY_READ),
			Capability.create(Strings.create(OWNER + "/kubernetes/ops/kitchen"), KubernetesAdapter.ABILITY_READ)));
		ACell result = adapter.health(twoNamespaces, in("cluster", "ops"));
		assertEquals(Vectors.of(Strings.create("kitchen"), Strings.create("shop")), RT.getIn(result, KubeFields.NAMESPACES),
			"the cluster's namespaces, narrowed to those the caller may read");
		assertEquals(List.of("Deployment kitchen/cook"), named(result, "problems"), "nodes are beyond its reach");
		assertEquals("2", str(result, "checked", "pods"));
		AVector<ACell> unchecked = RT.ensureVector(RT.getIn(result, KubeFields.UNCHECKED));
		boolean nodes = false;
		for (long i = 0; i < unchecked.count(); i++) {
			if ("nodes".equals(str(unchecked.get(i), "what"))) {
				nodes = true;
				assertEquals(Survey.NO_CLUSTER_GRANT.formatted("ops"), str(unchecked.get(i), "why"));
			}
		}
		assertTrue(nodes, unchecked.toString());
	}

	@Test
	void aGrantOnOneNamespaceIsEnoughForACallThatNamesIt() {
		RequestContext kitchen = OWNER_CTX.withCaps(Vectors.of(
			Capability.create(Abilities.OUTBOUND, Abilities.OUTBOUND_HTTP),
			Capability.create(Strings.create(OWNER + "/kubernetes/ops/kitchen"), KubernetesAdapter.ABILITY_READ),
			Capability.create(Strings.create(OWNER + "/kubernetes/ops/kitchen"), KubernetesAdapter.ABILITY_WRITE)));
		assertEquals("kitchen", str(adapter.health(kitchen, in("cluster", "ops", "namespace", "kitchen")), "namespace"));
		assertEquals("1", str(adapter.list(kitchen, in("cluster", "ops", "kind", "pods", "namespace", "kitchen")), "count"));
		ACell applied = adapter.apply(kitchen, in("cluster", "ops", "manifest", """
			apiVersion: v1
			kind: ConfigMap
			metadata:
			  name: menu
			  namespace: kitchen
			"""));
		assertTrue(str(applied, "applied").contains("menu"), applied.toString());
		assertThrows(AuthException.class, () -> adapter.list(kitchen, in("cluster", "ops", "kind", "pods", "namespace", "shop")));
	}

	@Test
	void aListAcrossNamespacesReadsThoseTheCallerMayRead() {
		RequestContext twoNamespaces = OWNER_CTX.withCaps(Vectors.of(
			Capability.create(Abilities.OUTBOUND, Abilities.OUTBOUND_HTTP),
			Capability.create(Strings.create(OWNER + "/kubernetes/ops/shop"), KubernetesAdapter.ABILITY_READ),
			Capability.create(Strings.create(OWNER + "/kubernetes/ops/kitchen"), KubernetesAdapter.ABILITY_READ)));
		ACell result = adapter.list(twoNamespaces, in("cluster", "ops", "kind", "pods", "allNamespaces", true));
		assertEquals(Vectors.of(Strings.create("kitchen"), Strings.create("shop")), RT.getIn(result, KubeFields.NAMESPACES));
		assertEquals("2", str(result, "count"));
	}

	@Test
	void aListOfSeveralNamespacesNamesThoseWithMoreItems() {
		RequestContext twoNamespaces = OWNER_CTX.withCaps(Vectors.of(
			Capability.create(Abilities.OUTBOUND, Abilities.OUTBOUND_HTTP),
			Capability.create(Strings.create(OWNER + "/kubernetes/ops/crowd"), KubernetesAdapter.ABILITY_READ),
			Capability.create(Strings.create(OWNER + "/kubernetes/ops/shop"), KubernetesAdapter.ABILITY_READ)));
		AMap<AString, ACell> query = in("cluster", "ops", "kind", "pods", "allNamespaces", true, "limit", 2);
		ACell result = adapter.list(twoNamespaces, query);
		assertEquals("3", str(result, "count"), "two of the crowd and the one in shop");
		assertEquals(KubernetesAdapter.NOTE_MORE_IN.formatted("crowd"), str(result, "note"));
		assertNull(RT.getIn(result, KubeFields.CONTINUE), "no one token continues several lists");
		InvalidInputException refused = assertThrows(InvalidInputException.class,
			() -> adapter.list(twoNamespaces, query.assoc(KubeFields.CONTINUE, Strings.create("2"))));
		assertEquals(KubernetesAdapter.CONTINUE_ONE.formatted(List.of("crowd", "shop")), refused.getMessage());
	}

	@Test
	void aNamedNamespaceIsTheWholeScope() {
		ACell result = adapter.health(OWNER_CTX, in("cluster", "ops", "namespace", "kitchen", "since", "10m"));
		assertEquals("kitchen", str(result, "namespace"));
		assertEquals(List.of("Deployment kitchen/cook"), named(result, "problems"), "nodes are not part of one namespace");
		assertEquals("10m", str(result, "since"));
		assertNull(RT.getIn(result, KubeFields.UNCHECKED));
		assertFalse(str(result, "checked").contains("member"));
	}

	@Test
	void refusalsComeBeforeAnythingIsRead() {
		assertThrows(AuthException.class, () -> adapter.health(OTHER_CTX, in("cluster", "ops")));
		assertThrows(AuthException.class, () -> adapter.overview(OTHER_CTX, in("cluster", "ops")));
		InvalidInputException since = assertThrows(InvalidInputException.class,
			() -> adapter.health(OWNER_CTX, in("cluster", "ops", "since", "soon")));
		assertEquals(KubernetesAdapter.BAD_SINCE, since.getMessage());
		assertThrows(ForbiddenException.class, () -> adapter.health(OWNER_CTX, in("cluster", "fenced", "namespace", "kitchen")));
		assertThrows(InvalidInputException.class, () -> adapter.overview(OWNER_CTX, in("cluster", "ops", "kind", "pods")),
			"a field it does not take");
	}
}
