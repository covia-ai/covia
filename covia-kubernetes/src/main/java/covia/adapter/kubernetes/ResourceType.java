package covia.adapter.kubernetes;

import java.util.List;

/**
 * One kind of object a cluster serves, from its API discovery.
 *
 * @param group      API group, empty for the core group
 * @param version    API version within the group
 * @param kind       Kind, as objects name it ({@code Deployment})
 * @param plural     Resource name in paths ({@code deployments})
 * @param singular   Singular resource name, possibly empty
 * @param shortNames kubectl short names ({@code deploy})
 * @param namespaced Whether objects of this kind live in a namespace
 * @param scalable   Whether the kind has a {@code scale} subresource
 */
record ResourceType(
		String group,
		String version,
		String kind,
		String plural,
		String singular,
		List<String> shortNames,
		boolean namespaced,
		boolean scalable) {

	/** {@code apps/v1}, or {@code v1} for the core group. */
	String apiVersion() {
		return group.isEmpty() ? version : group + "/" + version;
	}

	/** The same kind at another version of its group. */
	ResourceType atVersion(String otherVersion) {
		return otherVersion.equals(version) ? this
			: new ResourceType(group, otherVersion, kind, plural, singular, shortNames, namespaced, scalable);
	}

	/** The collection path, in {@code namespace} or across all namespaces when null. */
	String collectionPath(String namespace) {
		StringBuilder sb = new StringBuilder(group.isEmpty() ? "/api/" + version : "/apis/" + group + "/" + version);
		if (namespaced && namespace != null) sb.append("/namespaces/").append(namespace);
		return sb.append('/').append(plural).toString();
	}

	/** Its objects in {@code namespace}, or wherever there are any when null, as a message names them. */
	String allIn(String namespace) {
		if (!namespaced) return plural + " on the cluster";
		return plural + (namespace == null ? " in any namespace" : " in namespace \"" + namespace + "\"");
	}

	/** The path of one object. */
	String objectPath(String namespace, String name) {
		return collectionPath(namespace) + "/" + name;
	}
}
