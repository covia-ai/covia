package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.util.JSON;
import covia.exception.InvalidInputException;

class ResourceCatalogTest {

	private static final ResourceCatalog CATALOG = new ResourceCatalog(List.of(
		new ResourceType("", "v1", "Pod", "pods", "pod", List.of("po"), true, false),
		new ResourceType("", "v1", "Event", "events", "event", List.of("ev"), true, false),
		new ResourceType("", "v1", "Node", "nodes", "node", List.of("no"), false, false),
		new ResourceType("apps", "v1", "Deployment", "deployments", "deployment", List.of("deploy"), true, true),
		new ResourceType("events.k8s.io", "v1", "Event", "events", "event", List.of("ev"), true, false),
		new ResourceType("cert-manager.io", "v1", "Certificate", "certificates", "certificate", List.of("cert"), true, false)));

	@Test
	void discoveryNotesWhichKindsScale() {
		List<ResourceType> types = new ArrayList<>();
		ResourceCatalog.addDiscovered(types, "apps", "v1", JSON.parse("""
			{"resources":[{"name":"deployments","kind":"Deployment","namespaced":true},
			 {"name":"deployments/scale","kind":"Scale","namespaced":true},
			 {"name":"controllerrevisions","kind":"ControllerRevision","namespaced":true}]}"""));
		assertEquals(2, types.size(), "a subresource is not a kind");
		assertTrue(types.get(0).scalable());
		assertFalse(types.get(1).scalable());
		assertTrue(types.get(0).atVersion("v1beta2").scalable());
	}

	@Test
	void aKindIsFoundByAnyNameKubectlTakes() {
		for (String name : List.of("Deployment", "deployment", "deployments", "deploy", "DEPLOY", "deployments.apps")) {
			assertEquals("Deployment", CATALOG.find(name, null).kind(), name);
		}
		assertEquals("cert-manager.io", CATALOG.find("certificates.cert-manager.io", null).group());
	}

	@Test
	void theCoreGroupWinsUnlessAGroupIsNamed() {
		assertEquals("", CATALOG.find("events", null).group());
		assertEquals("events.k8s.io", CATALOG.find("Event", "events.k8s.io/v1").group());
		assertEquals("events.k8s.io", CATALOG.find("events.events.k8s.io", null).group());
	}

	@Test
	void anApiVersionPicksTheVersion() {
		ResourceType t = CATALOG.find("Deployment", "apps/v1beta2");
		assertEquals("apps/v1beta2", t.apiVersion());
		assertEquals("/apis/apps/v1beta2/namespaces/shop/deployments/web", t.objectPath("shop", "web"));
		assertEquals("/api/v1/nodes/node-1", CATALOG.find("no", null).objectPath("ignored", "node-1"));
		assertEquals("/api/v1/pods", CATALOG.find("po", null).collectionPath(null));
	}

	@Test
	void anUnknownKindNamesTheNearest() {
		assertNull(CATALOG.find("Deploymnet", null));
		InvalidInputException e = CATALOG.unknown("dev", "Deploymnet", null);
		assertTrue(e.getMessage().contains("Deployment (apps/v1)"), e.getMessage());
		assertEquals(List.of("Certificate (cert-manager.io/v1)"), CATALOG.closest("certs", 3));
		assertThrows(InvalidInputException.class, () -> CATALOG.find(null, null));
		assertThrows(InvalidInputException.class, () -> CATALOG.find("Pod", "a/b/c"));
	}
}
