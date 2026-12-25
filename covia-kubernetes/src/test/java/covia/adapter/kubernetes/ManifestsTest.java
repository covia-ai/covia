package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.exception.InvalidInputException;

class ManifestsTest {

	private static List<String> kinds(List<AMap<AString, ACell>> objects) {
		return objects.stream().map(Manifests::kindOf).toList();
	}

	@Test
	void yamlDocumentsAreReadInOrderWithNamespacesFirst() {
		List<AMap<AString, ACell>> objects = Manifests.read(Strings.create("""
			apiVersion: apps/v1
			kind: Deployment
			metadata: {name: web}
			spec: {replicas: 3, paused: no}
			---
			---
			apiVersion: v1
			kind: Namespace
			metadata: {name: shop}
			"""));
		assertEquals(List.of("Namespace", "Deployment"), kinds(objects));
		AMap<AString, ACell> web = objects.get(1);
		assertEquals(CVMLong.create(3), RT.getIn(web, "spec", "replicas"));
		assertEquals(CVMBool.FALSE, RT.getIn(web, "spec", "paused"), "YAML 1.1 booleans, as Kubernetes reads them");
	}

	@Test
	void timestampsStayText() {
		AMap<AString, ACell> cm = Manifests.read(Strings.create(
			"{apiVersion: v1, kind: ConfigMap, metadata: {name: c}, data: {since: 2024-01-01}}")).get(0);
		assertEquals(Strings.create("2024-01-01"), RT.getIn(cm, "data", "since"));
	}

	@Test
	void objectsArraysAndListsAreTaken() {
		AMap<AString, ACell> cm = Maps.of("apiVersion", "v1", "kind", "ConfigMap", "metadata", Maps.of("name", "a"));
		assertEquals(1, Manifests.read(cm).size());
		assertEquals(2, Manifests.read(Vectors.of(cm, cm.assoc(Strings.create("kind"), Strings.create("Secret")))).size());
		AMap<AString, ACell> list = Maps.of("apiVersion", "v1", "kind", "List", "items", Vectors.of(cm, cm));
		assertEquals(2, Manifests.read(list).size());
	}

	@Test
	void whatAnObjectLacksIsNamed() {
		InvalidInputException noName = assertThrows(InvalidInputException.class,
			() -> Manifests.read(Strings.create("apiVersion: v1\nkind: ConfigMap\nmetadata: {}\n")));
		assertEquals(Manifests.MISSING_FIELD.formatted("the manifest (ConfigMap)", "metadata.name"), noName.getMessage());
		InvalidInputException generated = assertThrows(InvalidInputException.class,
			() -> Manifests.read(Strings.create("apiVersion: v1\nkind: Pod\nmetadata: {generateName: p-}\n")));
		assertEquals(Manifests.GENERATE_NAME.formatted("the manifest (Pod)"), generated.getMessage());
		assertThrows(InvalidInputException.class, () -> Manifests.read(Strings.create("key: [unclosed")));
		assertThrows(InvalidInputException.class, () -> Manifests.read(Strings.create("a: 1\na: 2\n")), "duplicate keys");
		assertThrows(InvalidInputException.class, () -> Manifests.read(Strings.create("---\n")));
		assertThrows(InvalidInputException.class, () -> Manifests.read(null));
	}

	/** A message names the place, not the text there, which may be a secret value. */
	@Test
	void unreadableTextIsNotRepeated() {
		for (String value : List.of("hunter2: x: y", "\"hunter2", "[hunter2", "*hunter2", "!hunter2 x", "hunter2\n  password: hunter2")) {
			String text = "data:\n  password: " + value + "\n";
			String message = assertThrows(InvalidInputException.class, () -> Manifests.read(Strings.create(text)), value).getMessage();
			assertFalse(message.contains("hunter2"), message);
			assertTrue(message.contains("line "), message);
		}
	}

	@Test
	void forApplyLeavesOutWhatTheServerOwns() {
		AMap<AString, ACell> read = RT.castMap(convex.core.util.JSON.parse("""
			{"apiVersion":"v1","kind":"ConfigMap",
			 "metadata":{"name":"c","namespace":"old","uid":"u","resourceVersion":"7","generation":2,
			  "creationTimestamp":"2026-01-01T00:00:00Z","managedFields":[{}],
			  "annotations":{"kubectl.kubernetes.io/last-applied-configuration":"{}"}},
			 "data":{"k":"v"},"status":{"x":1}}"""));
		AMap<AString, ACell> sent = Manifests.forApply(read, "shop");
		String json = convex.core.util.JSON.toString(sent);
		for (String gone : List.of("uid", "resourceVersion", "generation", "creationTimestamp", "managedFields", "annotations", "status")) {
			assertFalse(json.contains(gone), gone + " in " + json);
		}
		assertEquals(Strings.create("shop"), RT.getIn(sent, "metadata", "namespace"));
		assertNull(RT.getIn(Manifests.forApply(read, null), "metadata", "namespace"), "a cluster-wide kind has no namespace");
		assertTrue(json.contains("\"k\":\"v\""), json);
	}
}
