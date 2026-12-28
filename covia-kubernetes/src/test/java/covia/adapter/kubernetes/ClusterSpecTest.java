package covia.adapter.kubernetes;

import static covia.adapter.SettingRefusals.assertNothingTyped;
import static covia.adapter.SettingRefusals.TYPED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.data.Strings;
import covia.utils.SettingPaths;
import covia.exception.ConfigurationException;

class ClusterSpecTest {

	@TempDir Path dir;

	private Path kubeconfig() throws Exception {
		return FakeKubernetes.writeKubeconfig(dir, "config.yaml", "https://k8s.example.test", "t", "team-a");
	}

	@Test
	void aRefusalNeverRepeatsWhatWasTyped() throws Exception {
		String kc = kubeconfig().toString();
		Path notYaml = Files.writeString(dir.resolve(TYPED + ".yaml"), "{" + TYPED);
		assertNothingTyped(KubernetesAdapter::new, Maps.of(TYPED, TYPED), Maps.of("clusters", TYPED),
			Maps.of("clusters", Maps.of(TYPED + " x", Maps.of("inCluster", true))));
		for (ACell cluster : new ACell[] {Strings.create(TYPED), Maps.of("inCluster", true, TYPED, TYPED),
				Maps.of("inCluster", TYPED), Maps.of("kubeconfig", "/" + TYPED), Maps.of("kubeconfig", TYPED + "\0"),
				Maps.of("kubeconfig", notYaml.toString()), Maps.of("kubeconfig", kc, "context", TYPED),
				Maps.of("inCluster", true, "user", TYPED), Maps.of("inCluster", true, "namespaces", Vectors.of(TYPED + "_"))}) {
			assertNothingTyped(KubernetesAdapter::new, Maps.of("clusters", Maps.of(TYPED, cluster)));
		}
	}

	@Test
	void aKubeconfigClusterTakesItsContextsNamespaceAsTheDefault() throws Exception {
		ClusterSpec spec = ClusterSpec.parse("at", "dev", Maps.of("kubeconfig", kubeconfig().toString(), "description", "Dev"), true);
		assertEquals("team-a", spec.defaultNamespace());
		assertEquals(ClusterSpec.VENUE_USER, spec.userRef());
		assertTrue(spec.allows("anything") && spec.reachesClusterScope());
		assertEquals("Dev", spec.description());
	}

	@Test
	void anAllowListBoundsTheDefaultAndTheClusterScope() throws Exception {
		ClusterSpec spec = ClusterSpec.parse("at", "dev", Maps.of("kubeconfig", kubeconfig().toString(),
			"namespaces", Vectors.of("shop", "kitchen")), true);
		assertEquals("shop", spec.defaultNamespace(), "the kubeconfig's namespace is not allowed, so the first allowed one");
		assertFalse(spec.allows("team-a"));
		assertFalse(spec.reachesClusterScope());
		assertEquals("team-a", ClusterSpec.chooseDefault("team-a", List.of("x", "team-a")));
	}

	@Test
	void aContextWithoutANamespaceFallsBackToDefault() throws Exception {
		ClusterSpec spec = ClusterSpec.parse("at", "dev", Maps.of("kubeconfig", kubeconfig().toString(), "context", "other"), true);
		assertEquals(ClusterSpec.FALLBACK_NAMESPACE, spec.defaultNamespace());
	}

	@Test
	void settingsThatCannotWorkAreRefused() throws Exception {
		String kc = kubeconfig().toString();
		String at = "at";
		assertRefused(ClusterSpec.NO_CONNECTION.formatted(at), Maps.of("user", "venue"));
		assertRefused(ClusterSpec.BOTH_CONNECTIONS.formatted(at), Maps.of("kubeconfig", kc, "inCluster", true));
		assertRefused(ClusterSpec.NO_SUCH_CONTEXT.formatted(at, List.of("fake", "other")),
			Maps.of("kubeconfig", kc, "context", "missing"));
		Path absent = dir.resolve("absent.yaml").toAbsolutePath().normalize();
		assertRefused(ClusterSpec.KUBECONFIG_UNREADABLE.formatted(at), Maps.of("kubeconfig", absent.toString()));
		assertRefused(ClusterSpec.BAD_NAMESPACE.formatted(at, 0), Maps.of("kubeconfig", kc, "namespaces", Vectors.of("Bad_Name")));
		assertRefused(ClusterSpec.BAD_NAMESPACES.formatted(at), Maps.of("kubeconfig", kc, "namespaces", Vectors.empty()));
		assertRefused("at: " + SettingPaths.UNKNOWN.formatted("2 of 2 by name", "", "context, description, inCluster, kubeconfig, namespaces, user"), Maps.of("kubeconfig", kc, "server", "x"));
		assertRefused(ClusterSpec.BAD_USER.formatted(at), Maps.of("kubeconfig", kc, "user", "bob"));
		assertThrows(ConfigurationException.class, () -> ClusterSpec.parse("at", "bad name", Maps.of("inCluster", true), true));
	}

	@Test
	void anInClusterSpecNeedsNoFile() {
		ClusterSpec spec = ClusterSpec.parse("at", "here", Maps.of("inCluster", true, "user", "did:key:z6MkOwner"), true);
		assertTrue(spec.inCluster());
		assertNull(spec.kubeconfig());
		assertEquals("did:key:z6MkOwner", spec.userRef());
	}

	private static void assertRefused(String expected, AMap<AString, ACell> settings) {
		ConfigurationException e = assertThrows(ConfigurationException.class, () -> ClusterSpec.parse("at", "c", settings, true));
		assertEquals(expected, e.getMessage());
	}
}
