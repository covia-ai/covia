package covia.adapter.kubernetes;

import java.util.Collections;
import java.util.List;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;

/**
 * Where a read of many objects looks: one namespace, several read one by one,
 * or the whole cluster at once.
 *
 * @param namespaces     Namespaces read one by one; a single null entry reads the whole cluster at once
 * @param named          Whether it is the one namespace a call acts in, rather than all the caller may read
 * @param clusterRefusal Why cluster-wide kinds may not be read, or null when they may
 */
record Scope(List<String> namespaces, boolean named, String clusterRefusal) {

	static Scope cluster() {
		return new Scope(Collections.singletonList(null), false, null);
	}

	static Scope namespace(String namespace, String clusterRefusal) {
		return new Scope(List.of(namespace), true, clusterRefusal);
	}

	static Scope namespaces(List<String> namespaces, String clusterRefusal) {
		return new Scope(List.copyOf(namespaces), false, clusterRefusal);
	}

	boolean wholeCluster() {
		return namespaces.get(0) == null;
	}

	/** {@code result} saying where it looked: {@code allNamespaces: true}, {@code namespace} or {@code namespaces}. */
	AMap<AString, ACell> addTo(AMap<AString, ACell> result) {
		if (wholeCluster()) return result.assoc(KubeFields.ALL_NAMESPACES, CVMBool.TRUE);
		if (named) return result.assoc(KubeFields.NAMESPACE, Strings.create(namespaces.get(0)));
		return result.assoc(KubeFields.NAMESPACES, KubeObject.cells(namespaces));
	}
}
