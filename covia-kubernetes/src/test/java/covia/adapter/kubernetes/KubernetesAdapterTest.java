package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.Blob;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.exception.AuthException;
import covia.exception.CapabilityDeniedException;
import covia.exception.ConfigurationException;
import covia.exception.ConflictException;
import covia.exception.ForbiddenException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.grid.Job;
import covia.grid.Status;
import covia.test.IntegrationTest;
import covia.utils.NearestNames;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * The adapter against a venue engine and {@link FakeKubernetes}, a loopback
 * stand-in for an API server: the operations, the owner's and the allow-list's
 * bounds, outbound authority on each request, and how each status the
 * cluster answers reaches an agent.
 */
@IntegrationTest
class KubernetesAdapterTest {

	private static final AString OWNER = Strings.create("did:test:kubernetes:owner");
	private static final AString OTHER = Strings.create("did:test:kubernetes:other");
	private static final RequestContext OWNER_CTX = RequestContext.of(OWNER);
	private static final RequestContext OTHER_CTX = RequestContext.of(OTHER);

	@TempDir static Path dir;
	private static FakeKubernetes fake;
	private static Engine engine;
	private static KubernetesAdapter adapter;
	/** The origin of a server nothing listens on. */
	private static String downOrigin;

	@BeforeAll
	static void boot() throws Exception {
		fake = new FakeKubernetes();
		Path good = fake.kubeconfig(dir, "good.yaml", FakeKubernetes.TOKEN, "shop");
		Path badToken = fake.kubeconfig(dir, "bad-token.yaml", "wrong-token", "shop");
		try (ServerSocket s = new ServerSocket(0)) {
			downOrigin = "http://127.0.0.1:" + s.getLocalPort();
		}
		Path unreachable = FakeKubernetes.writeKubeconfig(dir, "down.yaml", downOrigin, FakeKubernetes.TOKEN, "shop");

		AMap<AString, ACell> clusters = Maps.of(
			"dev", Maps.of("kubeconfig", good.toString(), "user", OWNER.toString(), "description", "Fake dev cluster"),
			"limited", Maps.of("kubeconfig", good.toString(), "user", OWNER.toString(), "namespaces", Vectors.of("shop")),
			"theirs", Maps.of("kubeconfig", good.toString(), "user", OTHER.toString()),
			"badtoken", Maps.of("kubeconfig", badToken.toString(), "user", OWNER.toString()),
			"down", Maps.of("kubeconfig", unreachable.toString(), "user", OWNER.toString()));
		engine = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ADAPTERS, Maps.of(Strings.create(KubernetesAdapter.NAME), Maps.of(KubernetesAdapter.K_CLUSTERS, clusters))));
		adapter = new KubernetesAdapter();
		engine.registerAdapter(adapter);
		Engine.addDemoAssets(engine);

		fake.put("""
			{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","namespace":"shop",
			 "annotations":{"kubectl.kubernetes.io/last-applied-configuration":"{...}"}},
			 "spec":{"replicas":2,"selector":{"matchLabels":{"app":"web"}}},"status":{"readyReplicas":2}}""");
		fake.put("""
			{"apiVersion":"v1","kind":"Pod","metadata":{"name":"web-1","namespace":"shop","labels":{"app":"web"},
			 "creationTimestamp":"2026-01-01T00:00:00Z"},
			 "status":{"phase":"Running","containerStatuses":[{"name":"app","ready":true}]}}""");
		fake.put("""
			{"apiVersion":"v1","kind":"Pod","metadata":{"name":"web-2","namespace":"shop","labels":{"app":"web"},
			 "creationTimestamp":"2026-01-02T00:00:00Z"},
			 "status":{"phase":"Running","containerStatuses":[{"name":"app","ready":true}]}}""");
		fake.put("""
			{"apiVersion":"v1","kind":"Pod","metadata":{"name":"web-3","namespace":"shop","labels":{"app":"web"},
			 "creationTimestamp":"2026-01-03T00:00:00Z"},"status":{"phase":"Pending"}}""");
		fake.put("""
			{"apiVersion":"v1","kind":"Pod","metadata":{"name":"cook-1","namespace":"kitchen"},"status":{"phase":"Running"}}""");
		fake.put("""
			{"apiVersion":"v1","kind":"Secret","metadata":{"name":"creds","namespace":"shop"},
			 "type":"Opaque","data":{"password":"c2VjcmV0"}}""");
		fake.put("""
			{"apiVersion":"v1","kind":"Secret","metadata":{"name":"legacy","namespace":"shop"},
			 "type":"Opaque","data":{"password":"c2VjcmV0"}}""");
		fake.put("""
			{"apiVersion":"v1","kind":"Node","metadata":{"name":"node-1"}}""");
		fake.putLog("shop", "web-1", "one\ntwo\nthree\n");
		fake.putLog("shop", "web-2", "newest pod\n");
	}

	@AfterAll
	static void shutdown() {
		engine.close();
		fake.close();
	}

	private static AMap<AString, ACell> in(Object... kv) {
		return Maps.of(kv);
	}

	/** Whether a {@code method} request was sent to {@code path}, carrying {@code param} when it is not null. */
	private static boolean sent(String method, String path, String param) {
		return fake.requests().stream().anyMatch(r -> {
			String[] parts = r.split("[ ?]", 3);
			return parts[0].equals(method) && parts[1].equals(path)
				&& (param == null || (parts.length > 2 && List.of(parts[2].split("&")).contains(param)));
		});
	}

	private static String str(ACell cell, String... path) {
		ACell v = cell;
		for (String p : path) v = RT.getIn(v, Strings.create(p));
		return v == null ? null : v.toString();
	}

	@Test
	void operationsRunAsJobs() {
		Job job = engine.jobs().invokeOperation("v/ops/kubernetes/get",
			in("cluster", "dev", "kind", "deploy", "name", "web", "namespace", "shop"), OWNER_CTX);
		ACell result = job.awaitResult(10_000);
		assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
		assertEquals("Deployment", str(result, "kind"));
	}

	@Test
	void clustersShowsOnlyThoseTheCallerMayUse() {
		ACell result = adapter.clusters(OWNER_CTX, null);
		AVector<ACell> list = RT.ensureVector(RT.getIn(result, KubeFields.CLUSTERS));
		String names = JSON.toString(list);
		assertTrue(names.contains("\"dev\"") && names.contains("\"limited\""), names);
		assertFalse(names.contains("\"theirs\""), names);
		ACell dev = null;
		ACell down = null;
		for (long i = 0; i < list.count(); i++) {
			if ("dev".equals(str(list.get(i), "name"))) dev = list.get(i);
			if ("down".equals(str(list.get(i), "name"))) down = list.get(i);
		}
		assertEquals(FakeKubernetes.VERSION, str(dev, "version"));
		assertEquals(CVMBool.TRUE, RT.getIn(dev, KubeFields.REACHABLE));
		assertEquals("all", str(dev, "namespaces"));
		assertEquals("shop", str(dev, "defaultNamespace"));
		assertEquals(CVMBool.FALSE, RT.getIn(down, KubeFields.REACHABLE));
		assertTrue(str(down, "error").startsWith(KubeClient.UNREACHABLE.formatted("down", downOrigin, "")), str(down, "error"));
	}

	@Test
	void resourcesListsDiscoveredKindsWithoutSubresources() {
		ACell result = adapter.resources(OWNER_CTX, in("cluster", "dev", "filter", "deploy"));
		assertEquals("1", str(result, "count"));
		AVector<ACell> rows = RT.ensureVector(RT.getIn(result, KubeFields.RESOURCES));
		assertEquals("apps/v1", str(rows.get(0), "apiVersion"));
		String all = adapter.resources(OWNER_CTX, in("cluster", "dev")).toString();
		assertFalse(all.contains("pods/log") || all.contains("deployments/scale"), all);
	}

	@Test
	void aGroupThatDoesNotAnswerLeavesTheRestDiscovered() throws Exception {
		try (FakeKubernetes partly = new FakeKubernetes()) {
			Path config = partly.kubeconfig(dir, "partly.yaml", FakeKubernetes.TOKEN, "shop");
			partly.setDown("metrics.k8s.io", true);
			ClusterSpec spec = ClusterSpec.parse("at", "partly", in("kubeconfig", config.toString(), "user", OWNER.toString()), true);
			KubeClient client = new KubeClient(spec, () -> engine);
			try {
				List<String> kinds = client.catalog(OWNER_CTX, false).types().stream().map(ResourceType::kind).toList();
				assertTrue(kinds.containsAll(List.of("Pod", "Deployment", "Certificate")), kinds.toString());
				assertFalse(kinds.contains("NodeMetrics"), kinds.toString());
				partly.setDown("metrics.k8s.io", false);
				assertTrue(client.catalog(OWNER_CTX, true).types().stream().anyMatch(k -> k.kind().equals("NodeMetrics")));
			} finally {
				client.close();
			}
		}
	}

	@Test
	void measuredUseIsListedByItsOwnKinds() {
		fake.put("""
			{"apiVersion":"metrics.k8s.io/v1beta1","kind":"PodMetrics","metadata":{"name":"web-1","namespace":"shop"},
			 "containers":[{"name":"app","usage":{"cpu":"12m","memory":"30Mi"}}]}""");
		ACell measured = adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "podmetrics", "full", true));
		assertEquals("metrics.k8s.io/v1beta1", str(measured, "apiVersion"));
		assertTrue(str(measured, "items").contains("30Mi"), str(measured, "items"));
		assertEquals("v1", str(adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "pods")), "apiVersion"), "pods are still Pods");
	}

	@Test
	void getTakesKubectlNamesAndStripsBookkeeping() {
		ACell web = adapter.get(OWNER_CTX, in("cluster", "dev", "name", "deployments.apps/web"));
		assertEquals("web", str(web, "metadata", "name"));
		assertNull(RT.getIn(web, KubeFields.METADATA, KubeFields.MANAGED_FIELDS));
		assertNull(RT.getIn(web, KubeFields.METADATA, KubeFields.ANNOTATIONS), "kubectl's last-applied copy is dropped");
		// The kubeconfig context's namespace is the default
		assertEquals("Deployment", str(adapter.get(OWNER_CTX, in("cluster", "dev", "kind", "deploy", "name", "web")), "kind"));
	}

	@Test
	void getHidesSecretValues() {
		ACell secret = adapter.get(OWNER_CTX, in("cluster", "dev", "kind", "secret", "name", "creds"));
		assertEquals(Views.HIDDEN.formatted(6), str(secret, "data", "password"));
		assertFalse(secret.toString().contains("c2VjcmV0"));
	}

	@Test
	void anUnknownKindNamesTheNearestKinds() {
		InvalidInputException e = assertThrows(InvalidInputException.class,
			() -> adapter.get(OWNER_CTX, in("cluster", "dev", "kind", "Deploymnet", "name", "web")));
		assertTrue(e.getMessage().contains("Deployment (apps/v1)"), e.getMessage());
	}

	@Test
	void anUnknownFieldIsRefusedWithTheFieldsTaken() {
		InvalidInputException e = assertThrows(InvalidInputException.class,
			() -> adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "pods", "namespce", "shop")));
		assertEquals(KubeInput.UNKNOWN_FIELD.formatted("kubernetes:list", "namespce", NearestNames.DID_YOU_MEAN.formatted("namespace"),
			String.join(", ", KubernetesAdapter.LIST_FIELDS)), e.getMessage());
		// An alias is taken for its field
		ACell rows = adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "pods", "ns", "shop", "labels", "app=web"));
		assertEquals("3", str(rows, "count"));
	}

	@Test
	void listReturnsTheServersTable() {
		ACell result = adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "po", "namespace", "shop"));
		assertEquals("[\"Name\",\"Status\",\"Age\"]", JSON.toString(RT.getIn(result, KubeFields.COLUMNS)), "wide columns are left out");
		assertEquals("3", str(result, "count"));
		// Other tests add pods as they run, so this looks for the pods put in at the start, not a total
		ACell all = adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "pods", "namespace", "all"));
		assertEquals("Namespace", str(RT.ensureVector(RT.getIn(all, KubeFields.COLUMNS)).get(0)));
		String rows = JSON.toString(RT.getIn(all, KubeFields.ROWS));
		assertTrue(rows.contains("[\"kitchen\",\"cook-1\",") && rows.contains("[\"shop\",\"web-1\","), rows);
	}

	@Test
	void listFullReturnsCleanObjects() {
		ACell result = adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "pods", "namespace", "shop", "full", true));
		AVector<ACell> items = RT.ensureVector(RT.getIn(result, KubeFields.ITEMS));
		assertEquals(3, items.count());
		assertEquals("Pod", str(items.get(0), "kind"));
		assertNull(RT.getIn(items.get(0), KubeFields.METADATA, KubeFields.MANAGED_FIELDS));
	}

	@Test
	void anEmptyListSaysSo() {
		ACell result = adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "configmaps", "namespace", "empty"));
		assertEquals("0", str(result, "count"));
		assertEquals(KubernetesAdapter.NOTE_EMPTY.formatted("configmaps in namespace \"empty\""), str(result, "note"));
	}

	@Test
	void applyCreatesThenConfiguresAndRoundTripsWhatGetReturns() {
		String yaml = """
			apiVersion: v1
			kind: ConfigMap
			metadata:
			  name: settings
			data:
			  mode: fast
			  since: 2024-01-01
			---
			apiVersion: v1
			kind: Namespace
			metadata:
			  name: fresh
			""";
		ACell first = adapter.apply(OWNER_CTX, in("cluster", "dev", "manifest", yaml, "namespace", "shop"));
		AVector<ACell> applied = RT.ensureVector(RT.getIn(first, KubeFields.APPLIED));
		assertEquals("Namespace", str(applied.get(0), "kind"), "namespaces go first");
		assertEquals("created", str(applied.get(1), "result"));
		assertEquals("2024-01-01", str(adapter.get(OWNER_CTX, in("cluster", "dev", "kind", "cm", "name", "settings")), "data", "since"),
			"a YAML date stays text");
		assertTrue(sent("PATCH", "/api/v1/namespaces/shop/configmaps/settings", "fieldManager=" + KubeClient.FIELD_MANAGER));

		AMap<AString, ACell> read = RT.castMap(adapter.get(OWNER_CTX, in("cluster", "dev", "kind", "cm", "name", "settings")));
		AMap<AString, ACell> edited = read.assoc(KubeFields.DATA, Maps.of("mode", "slow"));
		ACell second = adapter.apply(OWNER_CTX, in("cluster", "dev", "manifest", edited));
		assertEquals("configured", str(RT.ensureVector(RT.getIn(second, KubeFields.APPLIED)).get(0), "result"));
		String sent = fake.appliedBody("/api/v1/namespaces/shop/configmaps/settings");
		assertFalse(sent.contains("resourceVersion") || sent.contains("\"uid\"") || sent.contains("creationTimestamp"), sent);
		assertEquals("slow", str(adapter.get(OWNER_CTX, in("cluster", "dev", "kind", "cm", "name", "settings")), "data", "mode"));
	}

	@Test
	void aDryRunChangesNothing() {
		ACell result = adapter.apply(OWNER_CTX, in("cluster", "dev", "dryRun", true, "manifest",
			Maps.of("apiVersion", "v1", "kind", "ConfigMap", "metadata", Maps.of("name", "draft", "namespace", "shop"))));
		assertEquals("created (dry run)", str(RT.ensureVector(RT.getIn(result, KubeFields.APPLIED)).get(0), "result"));
		assertThrows(NotFoundException.class, () -> adapter.get(OWNER_CTX, in("cluster", "dev", "kind", "cm", "name", "draft")));
	}

	@Test
	void anObjectOfAKindJustDefinedCanBeAppliedNext() {
		AMap<AString, ACell> ring = Maps.of("apiVersion", "example.org/v1", "kind", "Ring", "metadata", Maps.of("name", "one", "namespace", "shop"));
		assertThrows(InvalidInputException.class, () -> adapter.apply(OWNER_CTX, in("cluster", "dev", "manifest", ring)));
		adapter.apply(OWNER_CTX, in("cluster", "dev", "manifest", """
			apiVersion: apiextensions.k8s.io/v1
			kind: CustomResourceDefinition
			metadata: {name: rings.example.org}
			spec:
			  group: example.org
			  scope: Namespaced
			  names: {plural: rings, singular: ring, kind: Ring}
			  versions: [{name: v1, served: true, storage: true}]
			"""));
		adapter.apply(OWNER_CTX, in("cluster", "dev", "manifest", ring));
		assertEquals("Ring", str(adapter.get(OWNER_CTX, in("cluster", "dev", "name", "rings/one")), "kind"));
	}

	@Test
	void anInvalidObjectCarriesWhatKubernetesSaid() {
		InvalidInputException e = assertThrows(InvalidInputException.class, () -> adapter.apply(OWNER_CTX, in("cluster", "dev",
			"manifest", Maps.of("apiVersion", "apps/v1", "kind", "Deployment", "metadata", Maps.of("name", "broken")))));
		assertEquals(KubeClient.INVALID.formatted("dev", "Deployment \"broken\" in namespace \"shop\"")
			+ KubeClient.SAYS.formatted("Deployment.apps \"broken\" is invalid: spec.selector: Required value"), e.getMessage());
	}

	@Test
	void aFailedApplySaysWhatWasAppliedAndWhatWasNot() {
		String yaml = """
			apiVersion: v1
			kind: ConfigMap
			metadata: {name: before}
			---
			apiVersion: apps/v1
			kind: Deployment
			metadata: {name: broken}
			---
			apiVersion: v1
			kind: ConfigMap
			metadata: {name: after}
			""";
		InvalidInputException e = assertThrows(InvalidInputException.class,
			() -> adapter.apply(OWNER_CTX, in("cluster", "dev", "manifest", yaml)));
		assertTrue(e.getMessage().contains(KubernetesAdapter.APPLIED_BEFORE.formatted("ConfigMap \"before\" in namespace \"shop\"")), e.getMessage());
		assertTrue(e.getMessage().endsWith(KubernetesAdapter.NOT_ATTEMPTED.formatted("ConfigMap \"after\" in namespace \"shop\"")), e.getMessage());
	}

	@Test
	void aConflictSuggestsForce() {
		ConflictException e = assertThrows(ConflictException.class, () -> adapter.apply(OWNER_CTX, in("cluster", "dev",
			"manifest", Maps.of("apiVersion", "v1", "kind", "ConfigMap",
				"metadata", Maps.of("name", "contested", "annotations", Maps.of("fake/conflict", "yes"))))));
		assertTrue(e.getMessage().endsWith(KubeClient.APPLY_CONFLICT_HINT), e.getMessage());
	}

	@Test
	void deleteIsSafeToRepeat() {
		adapter.apply(OWNER_CTX, in("cluster", "dev", "manifest",
			Maps.of("apiVersion", "v1", "kind", "ConfigMap", "metadata", Maps.of("name", "doomed"))));
		ACell first = adapter.delete(OWNER_CTX, in("cluster", "dev", "name", "configmap/doomed"));
		assertEquals(CVMBool.TRUE, RT.getIn(first, KubeFields.DELETED));
		ACell again = adapter.delete(OWNER_CTX, in("cluster", "dev", "name", "configmap/doomed"));
		assertEquals(CVMBool.FALSE, RT.getIn(again, KubeFields.DELETED));
		assertEquals(KubernetesAdapter.NOTE_ABSENT.formatted("ConfigMap \"doomed\" in namespace \"shop\""), str(again, "note"));
	}

	@Test
	void logsTailAPodOrFindAWorkloadsNewestReadyPod() {
		ACell tail = adapter.logs(OWNER_CTX, in("cluster", "dev", "pod", "web-1", "tail", "2"));
		assertEquals("two\nthree\n", str(tail, "log"));
		assertEquals("2", str(tail, "lines"));

		ACell chosen = adapter.logs(OWNER_CTX, in("cluster", "dev", "pod", "deployment/web"));
		assertEquals("web-2", str(chosen, "pod"), "the newest ready pod, not the newer pending one");
		assertEquals("[\"web-1\",\"web-3\"]", JSON.toString(RT.getIn(chosen, KubeFields.OTHER_PODS)));
		assertTrue(fake.requests().stream().anyMatch(r -> r.contains("/pods/web-2/log") && r.contains("limitBytes=")));
	}

	@Test
	void logsNotThereYetAreRefusedInKubernetesWords() {
		InvalidInputException waiting = assertThrows(InvalidInputException.class,
			() -> adapter.logs(OWNER_CTX, in("cluster", "dev", "pod", "web-3")));
		assertTrue(waiting.getMessage().endsWith(KubeClient.SAYS.formatted(
			"container \"app\" in pod \"web-3\" is waiting to start: ContainerCreating")), waiting.getMessage());
		assertThrows(InvalidInputException.class,
			() -> adapter.logs(OWNER_CTX, in("cluster", "dev", "pod", "web-1", "previous", true)));
	}

	/** A key's value as the cluster stores it. */
	private static String stored(String secret, String key) {
		JsonObject o = fake.object("/api/v1/namespaces/shop/secrets/" + secret);
		return new String(Base64.getDecoder().decode(o.getAsJsonObject("data").get(key).getAsString()), StandardCharsets.UTF_8);
	}

	@Test
	void secretValuesAreGeneratedInTheVenueAndNeverShown() {
		AMap<AString, ACell> generate = Maps.of("seed", "ed25519-seed", "password", "password");
		ACell first = adapter.secret(OWNER_CTX, in("cluster", "dev", "name", "venue3-identity", "generate", generate));
		assertEquals("created", str(first, "result"));
		String seed = stored("venue3-identity", "seed");
		String did = str(first, "keys", "seed", "did");
		assertEquals(UCAN.toDIDKey(AKeyPair.create(Blob.fromHex(seed)).getAccountKey()).toString(), did, "the did:key the stored seed makes");
		assertEquals("64", str(first, "keys", "seed", "bytes"));
		assertEquals("32", str(first, "keys", "password", "bytes"));
		assertEquals("generated", str(first, "keys", "password", "source"));
		assertFalse(JSON.toString(first).contains(seed) || JSON.toString(first).contains(stored("venue3-identity", "password")));
		String path = "/api/v1/namespaces/shop/secrets/venue3-identity";
		assertTrue(sent("POST", "/api/v1/namespaces/shop/secrets", "fieldManager=" + KubeClient.SECRET_FIELD_MANAGER));
		assertFalse(sent("PATCH", path, null), "a new Secret is created, not applied");

		ACell again = adapter.secret(OWNER_CTX, in("cluster", "dev", "name", "venue3-identity", "generate", generate));
		assertEquals("unchanged", str(again, "result"));
		assertEquals("kept", str(again, "keys", "seed", "source"));
		assertEquals(did, str(again, "keys", "seed", "did"), "a kept seed's identity is reported again");

		String password = stored("venue3-identity", "password");
		ACell rotated = adapter.secret(OWNER_CTX, in("cluster", "dev", "name", "venue3-identity", "generate", generate,
			"rotate", Vectors.of("password")));
		assertEquals("updated", str(rotated, "result"));
		assertEquals(did, str(rotated, "keys", "seed", "did"));
		assertFalse(password.equals(stored("venue3-identity", "password")));
		assertTrue(sent("PATCH", path, "fieldManager=" + KubeClient.SECRET_FIELD_MANAGER));
	}

	@Test
	void secretTakesGivenValuesAndOnlyTheCallersOwnSecrets() {
		Job set = engine.jobs().invokeOperation("v/ops/secret/set", in("name", "K8S_TEST_API_KEY", "value", "sk-test-value"), OWNER_CTX);
		set.awaitResult(10_000);
		assertEquals(Status.COMPLETE, set.getStatus(), set.getErrorMessage());
		ACell result = adapter.secret(OWNER_CTX, in("cluster", "dev", "name", "app-config",
			"values", Maps.of("user", "admin"), "from", Maps.of("apiKey", "s/K8S_TEST_API_KEY")));
		assertEquals("sk-test-value", stored("app-config", "apiKey"));
		assertEquals("admin", stored("app-config", "user"));
		assertEquals("from", str(result, "keys", "apiKey", "source"));
		assertFalse(JSON.toString(result).contains("sk-test-value"));

		String theirs = OTHER + "/s/THEIR_KEY";
		ForbiddenException other = assertThrows(ForbiddenException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "app-config", "from", Maps.of("apiKey", theirs))));
		assertEquals(KubernetesAdapter.FROM_OWN_ONLY.formatted("apiKey", theirs), other.getMessage());
		InvalidInputException missing = assertThrows(InvalidInputException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "app-config", "from", Maps.of("apiKey", "s/NO_SUCH_SECRET"))));
		assertEquals(KubernetesAdapter.FROM_MISSING.formatted("apiKey", "s/NO_SUCH_SECRET"), missing.getMessage());
	}

	@Test
	void secretKeepsTheKeysAlreadyThere() {
		String path = "/api/v1/namespaces/shop/secrets/legacy";
		String version = fake.object(path).getAsJsonObject("metadata").get("resourceVersion").getAsString();
		ACell result = adapter.secret(OWNER_CTX, in("cluster", "dev", "name", "legacy", "values", Maps.of("username", "bob")));
		assertEquals("updated", str(result, "result"));
		assertEquals("kept", str(result, "keys", "password", "source"));
		assertEquals("secret", stored("legacy", "password"));
		assertEquals("bob", stored("legacy", "username"));
		JsonObject written = JsonParser.parseString(fake.appliedBody(path)).getAsJsonObject();
		assertEquals("c2VjcmV0", written.getAsJsonObject("data").get("password").getAsString(), "a kept key is written back as it was");
		assertEquals(version, written.getAsJsonObject("metadata").get("resourceVersion").getAsString(), "at the version it was read at");
		assertTrue(sent("PATCH", path, "fieldManager=" + KubeClient.SECRET_FIELD_MANAGER));
		InvalidInputException retype = assertThrows(InvalidInputException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "legacy", "type", "kubernetes.io/tls", "values", Maps.of("username", "bob"))));
		assertEquals(KubernetesAdapter.TYPE_FIXED.formatted("Secret \"legacy\" in namespace \"shop\"", "Opaque", "kubernetes.io/tls"),
			retype.getMessage());
	}

	@Test
	void aSecretChangedOrCreatedMeanwhileIsNotOverwritten() {
		String changed = "/api/v1/namespaces/shop/secrets/contended";
		fake.put("""
			{"apiVersion":"v1","kind":"Secret","metadata":{"name":"contended","namespace":"shop"},
			 "type":"Opaque","data":{"password":"c2VjcmV0"}}""");
		fake.afterNextRead(changed, () -> fake.put("""
			{"apiVersion":"v1","kind":"Secret","metadata":{"name":"contended","namespace":"shop"},
			 "type":"Opaque","data":{"password":"b3RoZXI="}}"""));
		ConflictException stale = assertThrows(ConflictException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "contended", "values", Maps.of("username", "bob"))));
		assertTrue(stale.getMessage().endsWith(KubeClient.SECRET_CONFLICT_HINT), stale.getMessage());
		assertEquals("other", stored("contended", "password"), "the other writer's value stands");
		assertNull(fake.object(changed).getAsJsonObject("data").get("username"));

		String raced = "/api/v1/namespaces/shop/secrets/raced";
		fake.afterNextRead(raced, () -> fake.put("""
			{"apiVersion":"v1","kind":"Secret","metadata":{"name":"raced","namespace":"shop"},
			 "type":"Opaque","data":{"seed":"c2VjcmV0"}}"""));
		AMap<AString, ACell> seed = Maps.of("seed", "ed25519-seed");
		ConflictException created = assertThrows(ConflictException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "raced", "generate", seed)));
		assertTrue(created.getMessage().endsWith(KubeClient.SECRET_CONFLICT_HINT), created.getMessage());
		assertEquals("secret", stored("raced", "seed"), "the Secret created first stands");

		ACell again = adapter.secret(OWNER_CTX, in("cluster", "dev", "name", "raced", "generate", seed));
		assertEquals("unchanged", str(again, "result"));
		assertEquals("kept", str(again, "keys", "seed", "source"));
		assertEquals(Secrets.NOT_A_SEED, str(again, "keys", "seed", "note"), "a kept value that is no seed says so");
		assertNull(str(again, "keys", "seed", "did"));
	}

	@Test
	void secretInputMistakesAreNamed() {
		InvalidInputException kind = assertThrows(InvalidInputException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "s1", "generate", Maps.of("seed", "ed25519"))));
		assertEquals(KubernetesAdapter.UNKNOWN_GENERATOR.formatted("seed", "ed25519", NearestNames.DID_YOU_MEAN.formatted("ed25519-seed"),
			String.join(", ", Secrets.KINDS)), kind.getMessage());
		InvalidInputException key = assertThrows(InvalidInputException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "s1", "values", Maps.of("bad key", "x"))));
		assertEquals(KubernetesAdapter.BAD_KEY.formatted("bad key"), key.getMessage());
		InvalidInputException rotate = assertThrows(InvalidInputException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "s1", "values", Maps.of("a", "x"), "rotate", Vectors.of("a"))));
		assertEquals(KubernetesAdapter.ROTATE_NOT_GENERATED.formatted("a"), rotate.getMessage());
		InvalidInputException twice = assertThrows(InvalidInputException.class, () -> adapter.secret(OWNER_CTX,
			in("cluster", "dev", "name", "s1", "values", Maps.of("a", "x"), "generate", Maps.of("a", "token"))));
		assertEquals(KubernetesAdapter.KEY_TWICE.formatted("a"), twice.getMessage());
		InvalidInputException empty = assertThrows(InvalidInputException.class,
			() -> adapter.secret(OWNER_CTX, in("cluster", "dev", "name", "s1")));
		assertEquals(KubernetesAdapter.SECRET_EMPTY, empty.getMessage());
		assertThrows(AuthException.class, () -> adapter.secret(OTHER_CTX,
			in("cluster", "dev", "name", "s1", "generate", Maps.of("a", "token"))));
	}

	@Test
	void aWaitsTimeoutIsBounded() {
		assertEquals(KubernetesAdapter.DEFAULT_WAIT_SECONDS, KubernetesAdapter.timeout(waiting(Maps.empty())));
		assertEquals(0, KubernetesAdapter.timeout(waiting(Maps.of("timeout", "0"))));
		assertEquals(KubernetesAdapter.MAX_WAIT_SECONDS, KubernetesAdapter.timeout(waiting(Maps.of("timeout", "1h"))));
		InvalidInputException tooLong = assertThrows(InvalidInputException.class,
			() -> KubernetesAdapter.timeout(waiting(Maps.of("timeout", "61m"))));
		assertEquals(KubernetesAdapter.BAD_TIMEOUT, tooLong.getMessage());
	}

	private static KubeInput waiting(ACell input) {
		return KubeInput.read("kubernetes:wait", input, KubernetesAdapter.WAIT_FIELDS);
	}

	private static String deployment(String name, int replicas, String status) {
		return """
			{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"%s","namespace":"shop","generation":2},
			 "spec":{"replicas":%d,"selector":{"matchLabels":{"app":"%s"}},
			  "template":{"metadata":{"labels":{"app":"%s"}},"spec":{"containers":[{"name":"app","image":"nginx"}]}}},
			 "status":%s}""".formatted(name, replicas, name, name, status);
	}

	private static String deploymentPath(String name) {
		return "/apis/apps/v1/namespaces/shop/deployments/" + name;
	}

	private static final ResourceType DEPLOYMENT = new ResourceType("apps", "v1", "Deployment", "deployments", "deployment",
		List.of("deploy"), true, true);

	/** Where the Deployment in {@code json} stands, as the adapter judges it. */
	private static String detail(String json) {
		return Readiness.judge(Readiness.Goal.READY, DEPLOYMENT, JSON.parse(json)).detail();
	}

	@Test
	void scaleSetsReplicasThroughTheScaleSubresource() {
		String path = deploymentPath("api");
		fake.put(deployment("api", 2, "{}"));
		ACell scaled = adapter.scale(OWNER_CTX, in("cluster", "dev", "name", "deployment/api", "replicas", 4));
		assertEquals("scaled", str(scaled, "result"));
		assertEquals("2", str(scaled, "previous"));
		assertEquals("4", str(scaled, "replicas"));
		assertEquals(4, fake.object(path).getAsJsonObject("spec").get("replicas").getAsInt());
		assertEquals("nginx", fake.object(path).getAsJsonObject("spec").getAsJsonObject("template").getAsJsonObject("spec")
			.getAsJsonArray("containers").get(0).getAsJsonObject().get("image").getAsString(), "the rest of the object is untouched");
		assertTrue(sent("PATCH", path + "/scale", "fieldManager=" + KubeClient.SCALE_FIELD_MANAGER));

		ACell again = adapter.scale(OWNER_CTX, in("cluster", "dev", "kind", "deploy", "name", "api", "replicas", "4"));
		assertEquals("unchanged", str(again, "result"));
		assertEquals(KubernetesAdapter.NOTE_SCALE_UNCHANGED.formatted(4), str(again, "note"));
		assertEquals(1, fake.requests().stream().filter(r -> r.startsWith("PATCH " + path + "/scale")).count(),
			"nothing is written when the count is already right");
	}

	@Test
	void scaleRefusalsSayWhatWouldWork() {
		InvalidInputException kind = assertThrows(InvalidInputException.class,
			() -> adapter.scale(OWNER_CTX, in("cluster", "dev", "kind", "cm", "name", "settings", "replicas", 1)));
		assertEquals(KubernetesAdapter.NOT_SCALABLE.formatted("ConfigMap \"settings\" in namespace \"shop\"", "dev", "configmaps",
			"Deployment, ReplicaSet, StatefulSet"), kind.getMessage());
		InvalidInputException count = assertThrows(InvalidInputException.class,
			() -> adapter.scale(OWNER_CTX, in("cluster", "dev", "name", "deployment/web")));
		assertEquals(KubernetesAdapter.REPLICAS_REQUIRED.formatted("Deployment \"web\" in namespace \"shop\""), count.getMessage());
		assertThrows(InvalidInputException.class,
			() -> adapter.scale(OWNER_CTX, in("cluster", "dev", "name", "deployment/web", "replicas", -1)));
		assertThrows(NotFoundException.class,
			() -> adapter.scale(OWNER_CTX, in("cluster", "dev", "name", "deployment/nowhere", "replicas", 1)));
		assertThrows(AuthException.class,
			() -> adapter.scale(OTHER_CTX, in("cluster", "dev", "name", "deployment/web", "replicas", 1)));
	}

	@Test
	void restartStampsThePodTemplateUnderItsOwnFieldManager() {
		String path = deploymentPath("worker");
		fake.put(deployment("worker", 1, "{}"));
		ACell restarted = adapter.restart(OWNER_CTX, in("cluster", "dev", "name", "deployment/worker"));
		String at = Instant.ofEpochMilli(engine.currentTimestamp().longValue()).toString();
		assertEquals(at, str(restarted, "restartedAt"));
		assertEquals(KubernetesAdapter.NOTE_RESTARTED, str(restarted, "note"));
		JsonObject template = fake.object(path).getAsJsonObject("spec").getAsJsonObject("template");
		assertEquals(at, template.getAsJsonObject("metadata").getAsJsonObject("annotations")
			.get(KubeFields.RESTARTED_AT_ANNOTATION.toString()).getAsString());
		assertEquals("worker", template.getAsJsonObject("metadata").getAsJsonObject("labels").get("app").getAsString(),
			"the template's own labels stay");
		assertTrue(sent("PATCH", path, "fieldManager=" + KubeClient.RESTART_FIELD_MANAGER));

		fake.put("""
			{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"frozen","namespace":"shop"},
			 "spec":{"paused":true,"selector":{"matchLabels":{"app":"frozen"}}}}""");
		assertEquals(KubernetesAdapter.NOTE_PAUSED,
			str(adapter.restart(OWNER_CTX, in("cluster", "dev", "name", "deployment/frozen")), "note"));

		InvalidInputException pod = assertThrows(InvalidInputException.class,
			() -> adapter.restart(OWNER_CTX, in("cluster", "dev", "name", "pod/web-1")));
		assertEquals(KubernetesAdapter.NOT_RESTARTABLE.formatted("Pod \"web-1\" in namespace \"shop\""), pod.getMessage());
		assertThrows(AuthException.class, () -> adapter.restart(OTHER_CTX, in("cluster", "dev", "name", "deployment/worker")));
	}

	@Test
	void waitAnswersWhenARolloutCompletesWhileWatching() {
		String done = deployment("rollout", 3,
			"{\"observedGeneration\":2,\"replicas\":3,\"updatedReplicas\":3,\"availableReplicas\":3}");
		fake.put(deployment("rollout", 3, "{\"observedGeneration\":2,\"replicas\":4,\"updatedReplicas\":1,\"availableReplicas\":3}"));
		fake.onNextWatch(deploymentPath("rollout"), () -> fake.put(done));
		ACell result = waitUntil(OWNER_CTX, in("cluster", "dev", "name", "deployment/rollout"));
		assertEquals(CVMBool.TRUE, RT.getIn(result, KubeFields.MET));
		assertEquals("ready", str(result, "for"));
		assertEquals(detail(done), str(result, "state"));
		assertTrue(fake.requests().stream().anyMatch(r -> r.startsWith("GET /apis/apps/v1/namespaces/shop/deployments?")
			&& r.contains("watch=true") && r.contains("timeoutSeconds=")), fake.requests().toString());
	}

	@Test
	void waitSeesAChangeMadeBetweenItsLookAndItsWatch() {
		String done = deployment("between", 1,
			"{\"observedGeneration\":2,\"replicas\":1,\"updatedReplicas\":1,\"availableReplicas\":1}");
		fake.put(deployment("between", 1, "{\"observedGeneration\":1}"));
		fake.afterNextRead(deploymentPath("between"), () -> fake.put(done));
		ACell result = waitUntil(OWNER_CTX, in("cluster", "dev", "name", "deployment/between", "timeout", "1m"));
		assertEquals(detail(done), str(result, "state"));
	}

	@Test
	void waitForDeletionFollowsFinalizersToTheEnd() {
		String path = "/api/v1/namespaces/shop/configmaps/leaving";
		fake.put("""
			{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"leaving","namespace":"shop",
			 "deletionTimestamp":"2026-01-01T00:00:00Z","finalizers":["example.com/cleanup"]}}""");
		UnavailableException now = assertThrows(UnavailableException.class, () -> waitUntil(OWNER_CTX,
			in("cluster", "dev", "kind", "cm", "name", "leaving", "for", "deleted", "timeout", 0)));
		assertTrue(now.getMessage().contains("example.com/cleanup"), now.getMessage());

		fake.onNextWatch(path, () -> fake.remove(path));
		ACell gone = waitUntil(OWNER_CTX, in("cluster", "dev", "kind", "cm", "name", "leaving", "for", "deleted"));
		assertEquals(CVMBool.TRUE, RT.getIn(gone, KubeFields.MET));
		assertEquals("deleted", str(gone, "for"));
		// Counts only this object's watches: other tests watch the shared fake concurrently
		java.util.function.Predicate<String> watchingIt = r -> r.contains("watch=true") && r.contains("leaving");
		long watches = fake.requests().stream().filter(watchingIt).count();
		waitUntil(OWNER_CTX, in("cluster", "dev", "kind", "cm", "name", "leaving", "for", "deleted"));
		assertEquals(watches, fake.requests().stream().filter(watchingIt).count(), "an object already gone needs no watch");
	}

	@Test
	void waitLooksOnceAndNamesThePodsThatAreNotReady() {
		// In a namespace of its own, so its pod is not counted by tests listing pods in "shop"
		String status = "{\"observedGeneration\":2,\"replicas\":2,\"updatedReplicas\":2,\"availableReplicas\":0}";
		String deployment = deployment("badimage", 2, status).replace("\"namespace\":\"shop\"", "\"namespace\":\"rollouts\"");
		String pod = """
			{"apiVersion":"v1","kind":"Pod","metadata":{"name":"badimage-1","namespace":"rollouts","labels":{"app":"badimage"}},
			 "status":{"phase":"Pending","containerStatuses":[{"name":"app","ready":false,"restartCount":0,
			  "state":{"waiting":{"reason":"ImagePullBackOff","message":"Back-off pulling image \\"nginx:nope\\""}}}]}}""";
		fake.put(deployment);
		fake.put(pod);
		UnavailableException e = assertThrows(UnavailableException.class, () -> waitUntil(OWNER_CTX,
			in("cluster", "dev", "name", "deployment/badimage", "namespace", "rollouts", "timeout", 0)));
		assertEquals(KubernetesAdapter.NOT_YET.formatted("Deployment \"badimage\" in namespace \"rollouts\"", "ready",
			detail(deployment))
			+ KubernetesAdapter.PODS_NOT_READY.formatted("badimage-1 (" + Readiness.podProblem(JSON.parse(pod)) + ")"), e.getMessage());
		assertFalse(fake.requests().stream().anyMatch(r -> r.contains("watch=true") && r.contains("badimage")),
			"timeout 0 looks once without watching");
	}

	@Test
	void waitFailsAtOnceForWhatWillNotChangeByItself() {
		String stuck = deployment("stuck", 1, """
			{"observedGeneration":2,"replicas":1,"updatedReplicas":1,"availableReplicas":0,
			 "conditions":[{"type":"Progressing","status":"False","reason":"ProgressDeadlineExceeded",
			  "message":"ReplicaSet \\"stuck-1\\" has timed out progressing."}]}""");
		fake.put(stuck);
		InvalidStateException e = assertThrows(InvalidStateException.class,
			() -> waitUntil(OWNER_CTX, in("cluster", "dev", "name", "deployment/stuck")));
		assertEquals(KubernetesAdapter.WILL_NOT_BE.formatted("Deployment \"stuck\" in namespace \"shop\"", "ready", detail(stuck)),
			e.getMessage());
	}

	@Test
	void waitForAConditionOrAnUnknownGoal() {
		fake.put(deployment("available", 1, """
			{"observedGeneration":2,"conditions":[{"type":"Available","status":"True","reason":"MinimumReplicasAvailable"}]}"""));
		ACell met = waitUntil(OWNER_CTX, in("cluster", "dev", "name", "deployment/available", "until", "condition=available"));
		assertEquals("available=True", str(met, "for"));
		InvalidInputException goal = assertThrows(InvalidInputException.class,
			() -> waitUntil(OWNER_CTX, in("cluster", "dev", "name", "deployment/available", "for", "healthy")));
		assertEquals(Readiness.BAD_FOR, goal.getMessage());
		assertThrows(NotFoundException.class, () -> waitUntil(OWNER_CTX, in("cluster", "dev", "name", "deployment/absent")));
		assertThrows(AuthException.class, () -> waitUntil(OTHER_CTX, in("cluster", "dev", "name", "deployment/available")));
	}

	private static ACell waitUntil(RequestContext ctx, ACell input) {
		return adapter.waitUntil(ctx, input, new CompletableFuture<>());
	}

	@Test
	void cancellingAWaitEndsItsWatch() throws Exception {
		String path = deploymentPath("staying");
		fake.put(deployment("staying", 1, "{\"observedGeneration\":1}"));
		CountDownLatch watching = new CountDownLatch(1);
		fake.onNextWatch(path, watching::countDown);
		Job job = engine.jobs().invokeOperation("v/ops/kubernetes/wait",
			in("cluster", "dev", "name", "deployment/staying", "for", "deleted"), OWNER_CTX);
		assertTrue(watching.await(10, TimeUnit.SECONDS));
		engine.jobs().cancelJob(job.getID(), OWNER_CTX);
		assertEquals(Status.CANCELLED, job.getStatus());
		// The server learns that a watcher has gone when it next has something to send
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (fake.isWatched(path) && System.nanoTime() < deadline) {
			fake.put(deployment("staying", 1, "{\"observedGeneration\":1}"));
			Thread.sleep(20);
		}
		assertFalse(fake.isWatched(path));
	}

	@Test
	void anObjectDeletedWhileAwaitedIsNotFound() {
		String path = deploymentPath("vanishing");
		fake.put(deployment("vanishing", 1, "{\"observedGeneration\":1}"));
		fake.onNextWatch(path, () -> fake.remove(path));
		NotFoundException e = assertThrows(NotFoundException.class,
			() -> waitUntil(OWNER_CTX, in("cluster", "dev", "name", "deployment/vanishing")));
		assertEquals(KubernetesAdapter.GONE_WHILE_WAITING.formatted("Deployment \"vanishing\" in namespace \"shop\"", "ready"),
			e.getMessage());
	}

	@Test
	void anotherUsersClusterNeedsTheirDelegation() {
		assertThrows(AuthException.class, () -> adapter.get(OTHER_CTX, in("cluster", "dev", "kind", "deploy", "name", "web")));
		assertThrows(AuthException.class, () -> adapter.get(OWNER_CTX, in("cluster", "theirs", "kind", "deploy", "name", "web")));
		InvalidInputException e = assertThrows(InvalidInputException.class,
			() -> adapter.get(OWNER_CTX, in("kind", "deploy", "name", "web")));
		assertEquals(KubernetesAdapter.CLUSTER_REQUIRED.formatted("badtoken, dev, down, limited"), e.getMessage());
	}

	@Test
	void aRefusalNamesTheLeastThatWouldDo() {
		RequestContext stranger = RequestContext.of(Strings.create("did:test:kubernetes:stranger"));
		ForbiddenException none = assertThrows(ForbiddenException.class, () -> adapter.list(stranger, in("kind", "pods")));
		assertEquals(KubernetesAdapter.NO_CLUSTER_KNOWN, none.getMessage());
		CapabilityDeniedException named = assertThrows(CapabilityDeniedException.class,
			() -> adapter.list(stranger, in("cluster", "dev", "kind", "pods", "namespace", "kitchen")));
		assertTrue(named.getMessage().contains(OWNER + "/kubernetes/dev/kitchen"), named.getMessage());
	}

	@Test
	void namesThatWouldChangeTheRequestPathAreRefusedBeforeAnythingIsSent() {
		String escape = "x\\..\\..\\..\\kitchen\\pods\\cook-1";
		assertThrows(InvalidInputException.class,
			() -> adapter.get(OWNER_CTX, in("cluster", "limited", "kind", "pods", "name", escape)));
		assertThrows(InvalidInputException.class,
			() -> adapter.delete(OWNER_CTX, in("cluster", "limited", "kind", "pods", "name", escape)));
		for (String apiVersion : new String[] { "v1?", "apps/..", "apps%2Fv1", "../v1", "apps/v1/x" }) {
			assertThrows(InvalidInputException.class,
				() -> adapter.get(OWNER_CTX, in("cluster", "limited", "kind", "pods", "name", "web-1", "apiVersion", apiVersion)), apiVersion);
		}
		assertFalse(fake.requests().stream().anyMatch(r -> r.contains("kitchen/pods/cook-1")), fake.requests().toString());
	}

	@Test
	void theAllowListBoundsEveryCaller() {
		ForbiddenException ns = assertThrows(ForbiddenException.class,
			() -> adapter.list(OWNER_CTX, in("cluster", "limited", "kind", "pods", "namespace", "kitchen")));
		assertEquals(KubernetesAdapter.NAMESPACE_OUT_OF_REACH.formatted("limited", List.of("shop"), "kitchen"), ns.getMessage());
		assertThrows(ForbiddenException.class, () -> adapter.list(OWNER_CTX, in("cluster", "limited", "kind", "nodes")));
		ACell all = adapter.list(OWNER_CTX, in("cluster", "limited", "kind", "pods", "allNamespaces", true));
		assertEquals("3", str(all, "count"), "only the allowed namespace is listed");
	}

	@Test
	void eachRequestNeedsTheCallersOutboundAuthority() {
		RequestContext noEgress = OWNER_CTX.withCaps(Vectors.of(
			Capability.create(Strings.create(OWNER + "/kubernetes/dev"), KubernetesAdapter.ABILITY_READ)));
		assertThrows(CapabilityDeniedException.class,
			() -> adapter.get(noEgress, in("cluster", "dev", "kind", "deploy", "name", "web")));
	}

	@Test
	void clusterRefusalsAreTypedAndQuoted() {
		String says = KubeClient.SAYS.formatted("");
		ForbiddenException rbac = assertThrows(ForbiddenException.class,
			() -> adapter.list(OWNER_CTX, in("cluster", "dev", "kind", "pods", "namespace", FakeKubernetes.LOCKED_NAMESPACE)));
		assertTrue(rbac.getMessage().startsWith(KubeClient.FORBIDDEN.formatted("dev", "list pods in namespace \"locked\"") + says),
			rbac.getMessage());

		NotFoundException missing = assertThrows(NotFoundException.class,
			() -> adapter.get(OWNER_CTX, in("cluster", "dev", "kind", "cm", "name", "nothing-here")));
		assertTrue(missing.getMessage().startsWith(KubeClient.NOT_FOUND.formatted("dev", "ConfigMap \"nothing-here\" in namespace \"shop\"")),
			missing.getMessage());

		ConfigurationException token = assertThrows(ConfigurationException.class,
			() -> adapter.get(OWNER_CTX, in("cluster", "badtoken", "kind", "cm", "name", "x")));
		assertTrue(token.getMessage().startsWith(KubeClient.CREDENTIALS_REFUSED.formatted("badtoken", "badtoken")), token.getMessage());

		UnavailableException down = assertThrows(UnavailableException.class,
			() -> adapter.get(OWNER_CTX, in("cluster", "down", "kind", "cm", "name", "x")));
		assertTrue(down.getMessage().startsWith(KubeClient.UNREACHABLE.formatted("down", downOrigin, "")), down.getMessage());
	}
}
