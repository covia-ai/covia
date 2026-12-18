package covia.adapter.kubernetes;

import convex.core.data.AString;
import convex.core.data.Strings;

/** Field names of Kubernetes objects and of the adapter's results. */
final class KubeFields {
	private KubeFields() {}

	// Kubernetes objects
	static final AString API_VERSION = Strings.intern("apiVersion");
	static final AString KIND = Strings.intern("kind");
	static final AString METADATA = Strings.intern("metadata");
	static final AString NAME = Strings.intern("name");
	static final AString NAMESPACE = Strings.intern("namespace");
	static final AString ITEMS = Strings.intern("items");
	static final AString SPEC = Strings.intern("spec");
	static final AString STATUS = Strings.intern("status");
	static final AString DATA = Strings.intern("data");
	static final AString STRING_DATA = Strings.intern("stringData");
	static final AString TYPE = Strings.intern("type");
	static final AString ANNOTATIONS = Strings.intern("annotations");
	static final AString LABELS = Strings.intern("labels");
	static final AString MANAGED_FIELDS = Strings.intern("managedFields");
	static final AString RESOURCE_VERSION = Strings.intern("resourceVersion");
	static final AString UID = Strings.intern("uid");
	static final AString CREATION_TIMESTAMP = Strings.intern("creationTimestamp");
	static final AString GENERATION = Strings.intern("generation");
	static final AString SELF_LINK = Strings.intern("selfLink");
	static final AString GENERATE_NAME = Strings.intern("generateName");
	static final AString CONTINUE = Strings.intern("continue");
	static final AString SELECTOR = Strings.intern("selector");
	static final AString MATCH_LABELS = Strings.intern("matchLabels");
	static final AString MESSAGE = Strings.intern("message");
	static final AString REASON = Strings.intern("reason");
	static final AString CODE = Strings.intern("code");
	static final AString DETAILS = Strings.intern("details");
	static final AString CAUSES = Strings.intern("causes");
	static final AString FIELD = Strings.intern("field");
	static final AString PHASE = Strings.intern("phase");
	static final AString CONTAINERS = Strings.intern("containers");
	static final AString CONTAINER_STATUSES = Strings.intern("containerStatuses");
	static final AString READY = Strings.intern("ready");
	static final AString GIT_VERSION = Strings.intern("gitVersion");
	static final AString GROUPS = Strings.intern("groups");
	static final AString PREFERRED_VERSION = Strings.intern("preferredVersion");
	static final AString VERSIONS = Strings.intern("versions");
	static final AString VERSION = Strings.intern("version");
	static final AString COLUMN_DEFINITIONS = Strings.intern("columnDefinitions");
	static final AString ROWS = Strings.intern("rows");
	static final AString CELLS = Strings.intern("cells");
	static final AString OBJECT = Strings.intern("object");
	static final AString PRIORITY = Strings.intern("priority");
	static final AString REPLICAS = Strings.intern("replicas");
	static final AString TEMPLATE = Strings.intern("template");
	static final AString PAUSED = Strings.intern("paused");

	/** The pod-template annotation a rollout restart stamps, as {@code kubectl rollout restart} does. */
	static final AString RESTARTED_AT_ANNOTATION = Strings.intern("kubectl.kubernetes.io/restartedAt");

	/** The annotation kubectl's client-side apply keeps a whole copy of the object in. */
	static final AString LAST_APPLIED = Strings.intern("kubectl.kubernetes.io/last-applied-configuration");

	// Results
	static final AString CLUSTER = Strings.intern("cluster");
	static final AString CLUSTERS = Strings.intern("clusters");
	static final AString DESCRIPTION = Strings.intern("description");
	static final AString SERVER = Strings.intern("server");
	static final AString NAMESPACES = Strings.intern("namespaces");
	static final AString ALL_NAMESPACES = Strings.intern("allNamespaces");
	/** A cluster's {@code namespaces} when it has no allow-list. */
	static final AString ALL = Strings.intern("all");
	static final AString DEFAULT_NAMESPACE = Strings.intern("defaultNamespace");
	static final AString REACHABLE = Strings.intern("reachable");
	static final AString ERROR = Strings.intern("error");
	static final AString RESOURCES = Strings.intern("resources");
	static final AString COUNT = Strings.intern("count");
	static final AString SHORT_NAMES = Strings.intern("shortNames");
	static final AString NAMESPACED = Strings.intern("namespaced");
	static final AString COLUMNS = Strings.intern("columns");
	static final AString NOTE = Strings.intern("note");
	static final AString APPLIED = Strings.intern("applied");
	static final AString DRY_RUN = Strings.intern("dryRun");
	static final AString RESULT = Strings.intern("result");
	static final AString DELETED = Strings.intern("deleted");
	static final AString POD = Strings.intern("pod");
	static final AString CONTAINER = Strings.intern("container");
	static final AString LOG = Strings.intern("log");
	static final AString LINES = Strings.intern("lines");
	static final AString TRUNCATED = Strings.intern("truncated");
	static final AString OTHER_PODS = Strings.intern("otherPods");
	static final AString KEYS = Strings.intern("keys");
	static final AString PREVIOUS = Strings.intern("previous");
	static final AString RESTARTED_AT = Strings.intern("restartedAt");
	static final AString FOR = Strings.intern("for");
	static final AString MET = Strings.intern("met");
	static final AString STATE = Strings.intern("state");

	// Overview and health
	static final AString CHECKED_AT = Strings.intern("checkedAt");
	static final AString SINCE = Strings.intern("since");
	static final AString CHECKED = Strings.intern("checked");
	static final AString PROBLEMS = Strings.intern("problems");
	static final AString IN_PROGRESS = Strings.intern("inProgress");
	static final AString WARNINGS = Strings.intern("warnings");
	static final AString UNCHECKED = Strings.intern("unchecked");
	static final AString WHAT = Strings.intern("what");
	static final AString WHY = Strings.intern("why");
	static final AString OWNER = Strings.intern("owner");
	static final AString PROBLEM = Strings.intern("problem");
	static final AString PODS = Strings.intern("pods");
	static final AString LAST = Strings.intern("last");
	static final AString NODES = Strings.intern("nodes");
	static final AString CORDONED = Strings.intern("cordoned");
	static final AString ROLES = Strings.intern("roles");
	static final AString CPU = Strings.intern("cpu");
	static final AString MEMORY = Strings.intern("memory");
	static final AString CPU_REQUESTED = Strings.intern("cpuRequested");
	static final AString MEMORY_REQUESTED = Strings.intern("memoryRequested");
	static final AString KUBELET_VERSIONS = Strings.intern("kubeletVersions");
	static final AString EXTENSIONS = Strings.intern("extensions");
	static final AString GROUP = Strings.intern("group");
	static final AString KINDS = Strings.intern("kinds");
	static final AString MORE = Strings.intern("more");
	static final AString MANAGERS = Strings.intern("managers");
	static final AString STORAGE_CLASSES = Strings.intern("storageClasses");
	static final AString PROVISIONER = Strings.intern("provisioner");
	static final AString DEFAULT = Strings.intern("default");
	static final AString BINDING_MODE = Strings.intern("bindingMode");
	static final AString WORKLOADS = Strings.intern("workloads");
	static final AString CLAIMS = Strings.intern("claims");
	static final AString SERVICES = Strings.intern("services");
	static final AString JOBS = Strings.intern("jobs");
	static final AString ENDPOINTS = Strings.intern("endpoints");
}
