package covia.adapter.kubernetes;

import java.nio.file.Files;
import java.nio.file.Path;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.ModuleClassLoader;
import covia.venue.RequestContext;

/**
 * Child-process entry point for {@link KubernetesModuleIT}: boots a venue
 * with only covia.jar on the classpath, loads the shaded module, and applies,
 * lists and reads an object on {@link FakeKubernetes} and reviews the cluster, proving the module's
 * Kubernetes client works from inside the module class loader.
 */
public final class KubernetesModuleSmokeMain {
	private KubernetesModuleSmokeMain() {}

	public static void main(String[] args) throws Exception {
		AString owner = Strings.create("did:key:zKubernetesModuleSmoke");
		Path dir = Files.createTempDirectory("covia-kubernetes-smoke");
		Engine engine = null;
		try (FakeKubernetes fake = new FakeKubernetes()) {
			Path kubeconfig = fake.kubeconfig(dir, "config.yaml", FakeKubernetes.TOKEN, "smoke");
			AMap<AString, ACell> config = Maps.of(
				Config.MODULES, Vectors.of(Maps.of("path", args[0])),
				Config.USERS, Maps.of(Config.AUTO_CREATE, true),
				Config.ADAPTERS, Maps.of(Strings.create("kubernetes"), Maps.of("clusters",
					Maps.of("fake", Maps.of("kubeconfig", kubeconfig.toString(), "user", owner.toString())))));
			engine = Engine.createRealTime(config);
			Engine.addDemoAssets(engine);
			AAdapter adapter = engine.getAdapter("kubernetes");
			if (adapter == null) throw new AssertionError("Kubernetes adapter did not load");
			if (!(adapter.getClass().getClassLoader() instanceof ModuleClassLoader)) {
				throw new AssertionError("Adapter was not loaded as a module: " + adapter.getClass().getClassLoader());
			}
			if (engine.resolvePath(Strings.create("v/skills/root/kubernetes"), engine.venueContext()) == null) {
				throw new AssertionError("Kubernetes module skill was not installed");
			}
			RequestContext user = RequestContext.of(owner);
			ACell applied = run(engine, user, "v/ops/kubernetes/apply", Maps.of("manifest",
				"apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: smoke\ndata:\n  hello: module\n"));
			if (!applied.toString().contains("created")) throw new AssertionError("Bad apply result: " + applied);
			ACell read = run(engine, user, "v/ops/kubernetes/get", Maps.of("kind", "cm", "name", "smoke"));
			if (!"module".equals(String.valueOf(RT.getIn(read, Strings.create("data"), Strings.create("hello"))))) {
				throw new AssertionError("Bad get result: " + read);
			}
			ACell listed = run(engine, user, "v/ops/kubernetes/list", Maps.of("kind", "configmaps"));
			if (!listed.toString().contains("smoke")) throw new AssertionError("Bad list result: " + listed);
			fake.put("""
				{"apiVersion":"v1","kind":"Node","metadata":{"name":"node-1"},"spec":{"unschedulable":true},
				 "status":{"conditions":[{"type":"Ready","status":"True"}],"allocatable":{"cpu":"2","memory":"4Gi"}}}""");
			ACell overview = run(engine, user, "v/ops/kubernetes/overview", Maps.empty());
			if (!"1".equals(String.valueOf(RT.getIn(overview, Strings.create("nodes"), Strings.create("cordoned"))))) {
				throw new AssertionError("Bad overview result: " + overview);
			}
			ACell health = run(engine, user, "v/ops/kubernetes/health", Maps.empty());
			if (!String.valueOf(RT.getIn(health, Strings.create("problems"))).contains("node-1")) {
				throw new AssertionError("Bad health result: " + health);
			}
			System.out.println("KUBERNETES_MODULE_SMOKE_OK");
		} finally {
			if (engine != null) engine.close();
			try (var paths = Files.walk(dir)) {
				paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
			}
		}
	}

	private static ACell run(Engine engine, RequestContext user, String operation, AMap<AString, ACell> input) {
		Job job = engine.jobs().invokeOperation(operation, input, user);
		ACell result = job.awaitResult(60_000);
		if (job.getStatus() != Status.COMPLETE) throw new AssertionError(operation + " failed: " + job.getErrorMessage());
		return RT.cvm(result);
	}
}
