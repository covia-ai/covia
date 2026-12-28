package covia.adapter.kubernetes;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * An in-process stand-in for a Kubernetes API server on a loopback port:
 * discovery for a few core and apps kinds, objects kept in memory, list as
 * a plain list or a server-side Table, server-side apply (create or merge,
 * dry run), JSON merge patch, create, delete, the scale subresource of
 * Deployments, StatefulSets and ReplicaSets, pod logs, watches of one object,
 * kinds added by a CustomResourceDefinition, and the
 * error statuses a real server returns (401 for a wrong token, 403 for
 * namespace {@code locked}, 404, 409 for an object annotated
 * {@code fake/conflict}, a stale {@code resourceVersion} or a create of an
 * object that exists, 422 for a Deployment without a selector). Requests are
 * recorded for assertions.
 */
public final class FakeKubernetes implements AutoCloseable {

	public static final String TOKEN = "fake-token";
	public static final String VERSION = "v1.35.0-fake";
	public static final String LOCKED_NAMESPACE = "locked";
	public static final String CREATED = "2026-01-01T00:00:00Z";

	record Kind(String group, String version, String plural, String kind, boolean namespaced, String... shortNames) {
		String prefix() {
			return group.isEmpty() ? "/api/" + version : "/apis/" + group + "/" + version;
		}

		boolean scalable() {
			return kind.equals("Deployment") || kind.equals("StatefulSet") || kind.equals("ReplicaSet");
		}
	}

	/** An open watch of one object: the events still to send on it. */
	private record Watcher(String path, BlockingQueue<String> events) {}

	static final List<Kind> KINDS = List.of(
		new Kind("", "v1", "pods", "Pod", true, "po"),
		new Kind("", "v1", "services", "Service", true, "svc"),
		new Kind("", "v1", "configmaps", "ConfigMap", true, "cm"),
		new Kind("", "v1", "secrets", "Secret", true),
		new Kind("", "v1", "events", "Event", true, "ev"),
		new Kind("", "v1", "namespaces", "Namespace", false, "ns"),
		new Kind("", "v1", "nodes", "Node", false, "no"),
		new Kind("", "v1", "persistentvolumeclaims", "PersistentVolumeClaim", true, "pvc"),
		new Kind("apps", "v1", "deployments", "Deployment", true, "deploy"),
		new Kind("apps", "v1", "statefulsets", "StatefulSet", true, "sts"),
		new Kind("apps", "v1", "daemonsets", "DaemonSet", true, "ds"),
		new Kind("apps", "v1", "replicasets", "ReplicaSet", true, "rs"),
		new Kind("batch", "v1", "jobs", "Job", true),
		new Kind("batch", "v1", "cronjobs", "CronJob", true, "cj"),
		new Kind("discovery.k8s.io", "v1", "endpointslices", "EndpointSlice", true),
		new Kind("networking.k8s.io", "v1", "ingresses", "Ingress", true, "ing"),
		new Kind("storage.k8s.io", "v1", "storageclasses", "StorageClass", false, "sc"),
		new Kind("apiextensions.k8s.io", "v1", "customresourcedefinitions", "CustomResourceDefinition", false, "crd"),
		new Kind("cert-manager.io", "v1", "certificates", "Certificate", true, "cert"),
		new Kind("metrics.k8s.io", "v1beta1", "nodes", "NodeMetrics", false),
		new Kind("metrics.k8s.io", "v1beta1", "pods", "PodMetrics", true));

	private final HttpServer server;
	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
	/** Objects by path, such as {@code /apis/apps/v1/namespaces/shop/deployments/web}. */
	private final Map<String, JsonObject> objects = new ConcurrentHashMap<>();
	private final Map<String, String> logs = new ConcurrentHashMap<>();
	private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
	private final AtomicLong versions = new AtomicLong(1);
	/** The last apply or create body sent for each object path. */
	private final Map<String, String> applied = new ConcurrentHashMap<>();
	/** What happens once, after the next read of an object path is answered and before the reply is sent. */
	private final Map<String, Runnable> afterRead = new ConcurrentHashMap<>();
	/** What happens once, when the next watch of an object path has started. */
	private final Map<String, Runnable> onWatch = new ConcurrentHashMap<>();
	private final List<Watcher> watchers = new CopyOnWriteArrayList<>();
	/** API groups whose backing service does not answer, as an aggregated API's may not. */
	private final Set<String> down = ConcurrentHashMap.newKeySet();
	/** The kinds served: {@link #KINDS}, and those that applied CustomResourceDefinitions add. */
	private final List<Kind> served = new CopyOnWriteArrayList<>(KINDS);

	public FakeKubernetes() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", this::handle);
		server.setExecutor(executor);
		server.start();
	}

	public String url() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	/** Writes a kubeconfig for this server with {@code token}, whose context's namespace is {@code namespace}. */
	public Path kubeconfig(Path dir, String fileName, String token, String namespace) throws IOException {
		return writeKubeconfig(dir, fileName, url(), token, namespace);
	}

	static Path writeKubeconfig(Path dir, String fileName, String server, String token, String namespace) throws IOException {
		String yaml = """
			apiVersion: v1
			kind: Config
			clusters:
			- name: fake
			  cluster:
			    server: %s
			users:
			- name: agent
			  user:
			    token: %s
			contexts:
			- name: fake
			  context:
			    cluster: fake
			    user: agent
			    namespace: %s
			- name: other
			  context:
			    cluster: fake
			    user: agent
			current-context: fake
			""".formatted(server, token, namespace);
		Path file = dir.resolve(fileName);
		Files.writeString(file, yaml, StandardCharsets.UTF_8);
		return file;
	}

	/** Stores an object given as JSON, filling in what the server would. */
	public void put(String json) {
		JsonObject o = JsonParser.parseString(json).getAsJsonObject();
		Kind kind = kindOf(o.get("kind").getAsString());
		JsonObject meta = o.getAsJsonObject("metadata");
		String ns = kind.namespaced() ? meta.get("namespace").getAsString() : null;
		meta.addProperty("uid", "uid-" + meta.get("name").getAsString());
		meta.addProperty("resourceVersion", Long.toString(versions.incrementAndGet()));
		if (!meta.has("creationTimestamp")) meta.addProperty("creationTimestamp", CREATED);
		String path = path(kind, ns, meta.get("name").getAsString());
		JsonObject before = objects.put(path, o);
		changed(path, before == null ? "ADDED" : "MODIFIED", o);
	}

	/** Removes the object at {@code path}, as a deletion that has finished. */
	public void remove(String path) {
		JsonObject gone = objects.remove(path);
		if (gone != null) changed(path, "DELETED", gone);
	}

	public void putLog(String namespace, String pod, String text) {
		logs.put(namespace + "/" + pod, text);
	}

	public JsonObject object(String path) {
		return objects.get(path);
	}

	public List<String> requests() {
		synchronized (requests) {
			return List.copyOf(requests);
		}
	}

	/** The last apply or create body sent for the object at {@code path}. */
	public String appliedBody(String path) {
		return applied.get(path);
	}

	/**
	 * Runs {@code action} once, when the object at {@code path} is next read:
	 * after the reply is decided and before it is sent, so the reader's next
	 * request sees what another writer did in between.
	 */
	public void afterNextRead(String path, Runnable action) {
		afterRead.put(path, action);
	}

	/**
	 * Runs {@code action} once, when a watch of the object at {@code path} has
	 * started, so what it changes reaches the watcher as an event.
	 */
	public void onNextWatch(String path, Runnable action) {
		onWatch.put(path, action);
	}

	/** Whether a watch of the object at {@code path} is open. */
	public boolean isWatched(String path) {
		return watchers.stream().anyMatch(w -> w.path().equals(path));
	}

	/** Makes the service behind an API group fail, or answer again. */
	public void setDown(String group, boolean isDown) {
		if (isDown) down.add(group);
		else down.remove(group);
	}

	/** Queues an event for every open watch of {@code path}. */
	private void changed(String path, String type, JsonObject o) {
		String event = event(type, o);
		for (Watcher w : watchers) if (w.path().equals(path)) w.events().add(event);
	}

	private static String event(String type, JsonObject o) {
		JsonObject e = new JsonObject();
		e.addProperty("type", type);
		e.add("object", withManagedFields(o));
		return e.toString();
	}

	private Kind kindOf(String kind) {
		for (Kind k : served) if (k.kind().equals(kind)) return k;
		throw new IllegalArgumentException("fake has no kind " + kind);
	}

	static String path(Kind kind, String namespace, String name) {
		String base = kind.prefix() + (kind.namespaced() ? "/namespaces/" + namespace : "") + "/" + kind.plural();
		return name == null ? base : base + "/" + name;
	}

	// ------------------------------------------------------------ handling

	private void handle(HttpExchange ex) throws IOException {
		try (ex) {
			String method = ex.getRequestMethod();
			String rawPath = ex.getRequestURI().getRawPath();
			Map<String, String> query = query(ex.getRequestURI().getRawQuery());
			requests.add(method + " " + rawPath + (ex.getRequestURI().getRawQuery() == null ? "" : "?" + ex.getRequestURI().getRawQuery()));
			String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
				status(ex, 401, "Unauthorized", "Unauthorized");
				return;
			}
			if (!acceptable(ex.getRequestHeaders().getFirst("Accept"))) {
				status(ex, 406, "NotAcceptable",
					"only the following media types are accepted: application/json, application/yaml, application/vnd.kubernetes.protobuf");
				return;
			}
			switch (rawPath) {
				case "/version" -> json(ex, 200, "{\"major\":\"1\",\"minor\":\"35\",\"gitVersion\":\"" + VERSION + "\"}");
				case "/api/v1" -> json(ex, 200, discovery("", "v1"));
				case "/apis" -> json(ex, 200, groups());
				default -> {
					String group = discoveryGroup(rawPath);
					if (group != null && down.contains(group)) status(ex, 503, "ServiceUnavailable", "service unavailable");
					else if (group != null) json(ex, 200, discovery(group, rawPath.substring(rawPath.lastIndexOf('/') + 1)));
					else resource(ex, method, rawPath, query, body);
				}
			}
		}
	}

	/**
	 * Whether a real API server would answer this {@code Accept}: it negotiates
	 * against its JSON, YAML and protobuf encoders for every response, a pod's
	 * plain-text log included, so {@code text/plain} alone is refused.
	 */
	private static boolean acceptable(String accept) {
		if (accept == null) return true;
		for (String part : accept.split(",")) {
			String type = part.split(";")[0].trim();
			if (type.equals("*/*") || type.equals("application/*") || type.equals("application/json")
					|| type.equals("application/yaml") || type.equals("application/vnd.kubernetes.protobuf")) {
				return true;
			}
		}
		return false;
	}

	/** The API groups beyond the core one, each served at one version. */
	private String groups() {
		JsonArray groups = new JsonArray();
		Map<String, String> byGroup = new LinkedHashMap<>();
		for (Kind k : served) if (!k.group().isEmpty()) byGroup.put(k.group(), k.version());
		for (var g : byGroup.entrySet()) {
			JsonObject v = new JsonObject();
			v.addProperty("groupVersion", g.getKey() + "/" + g.getValue());
			v.addProperty("version", g.getValue());
			JsonArray versions = new JsonArray();
			versions.add(v);
			JsonObject group = new JsonObject();
			group.addProperty("name", g.getKey());
			group.add("versions", versions);
			group.add("preferredVersion", v.deepCopy());
			groups.add(group);
		}
		JsonObject list = new JsonObject();
		list.addProperty("kind", "APIGroupList");
		list.add("groups", groups);
		return list.toString();
	}

	/** The group whose discovery document {@code path} asks for ({@code /apis/<group>/<version>}), or null. */
	private String discoveryGroup(String path) {
		String[] parts = path.split("/");
		if (parts.length != 4 || !parts[1].equals("apis")) return null;
		return served.stream().anyMatch(k -> k.group().equals(parts[2]) && k.version().equals(parts[3])) ? parts[2] : null;
	}

	private String discovery(String group, String version) {
		JsonArray resources = new JsonArray();
		for (Kind k : served) {
			if (!k.group().equals(group)) continue;
			JsonObject r = new JsonObject();
			r.addProperty("name", k.plural());
			r.addProperty("singularName", k.kind().toLowerCase());
			r.addProperty("kind", k.kind());
			r.addProperty("namespaced", k.namespaced());
			JsonArray sn = new JsonArray();
			for (String s : k.shortNames()) sn.add(s);
			if (!sn.isEmpty()) r.add("shortNames", sn);
			resources.add(r);
			if (k.scalable()) {
				JsonObject scale = new JsonObject();
				scale.addProperty("name", k.plural() + "/scale");
				scale.addProperty("kind", "Scale");
				scale.addProperty("group", "autoscaling");
				scale.addProperty("version", "v1");
				scale.addProperty("namespaced", true);
				resources.add(scale);
			}
			if (k.kind().equals("Pod")) {
				JsonObject log = new JsonObject();
				log.addProperty("name", "pods/log");
				log.addProperty("kind", "Pod");
				log.addProperty("namespaced", true);
				resources.add(log);
			}
		}
		JsonObject list = new JsonObject();
		list.addProperty("kind", "APIResourceList");
		list.addProperty("groupVersion", group.isEmpty() ? version : group + "/" + version);
		list.add("resources", resources);
		return list.toString();
	}

	private void resource(HttpExchange ex, String method, String rawPath, Map<String, String> query, String body) throws IOException {
		String[] parts = rawPath.split("/");
		// /api/v1/... → ["", "api", "v1", ...]; /apis/g/v/... → ["", "apis", g, v, ...]
		int start;
		String group;
		if (parts.length > 2 && parts[1].equals("api")) {
			group = "";
			start = 3;
		} else if (parts.length > 3 && parts[1].equals("apis")) {
			group = parts[2];
			start = 4;
		} else {
			status(ex, 404, "NotFound", "the server could not find the requested resource");
			return;
		}
		List<String> seg = List.of(parts).subList(start, parts.length);
		String ns = null;
		String plural;
		String name = null;
		String sub = null;
		if (seg.size() >= 3 && seg.get(0).equals("namespaces")) {
			ns = seg.get(1);
			plural = seg.get(2);
			if (seg.size() > 3) name = seg.get(3);
			if (seg.size() > 4) sub = seg.get(4);
		} else if (!seg.isEmpty()) {
			plural = seg.get(0);
			if (seg.size() > 1) name = seg.get(1);
		} else {
			status(ex, 404, "NotFound", "the server could not find the requested resource");
			return;
		}
		Kind kind = null;
		for (Kind k : served) if (k.group().equals(group) && k.plural().equals(plural)) kind = k;
		if (kind == null) {
			status(ex, 404, "NotFound", "the server could not find the requested resource");
			return;
		}
		if (LOCKED_NAMESPACE.equals(ns)) {
			status(ex, 403, "Forbidden", kind.plural() + " is forbidden: User \"system:serviceaccount:covia:venue\" cannot "
				+ method.toLowerCase() + " resource \"" + kind.plural() + "\" in the namespace \"" + ns + "\"");
			return;
		}
		boolean dryRun = "All".equals(query.get("dryRun"));
		String contentType = ex.getRequestHeaders().getFirst("Content-Type");
		boolean mergePatch = contentType != null && contentType.startsWith("application/merge-patch+json");
		if (name == null) {
			switch (method) {
				case "GET" -> {
					if ("true".equals(query.get("watch"))) watch(ex, kind, ns, query);
					else list(ex, kind, ns, query);
				}
				case "POST" -> create(ex, kind, ns, body, dryRun);
				default -> status(ex, 405, "MethodNotAllowed", "the server does not allow this method on the requested resource");
			}
			return;
		}
		String objectPath = path(kind, ns, name);
		if ("log".equals(sub)) {
			String text = logs.get(ns + "/" + name);
			boolean exists = text != null || objects.containsKey(objectPath);
			if (!exists) {
				status(ex, 404, "NotFound", "pods \"" + name + "\" not found");
				return;
			}
			// A container with nothing to read yet, or no earlier run, is a bad request to a real server
			if ("true".equals(query.get("previous"))) {
				status(ex, 400, "BadRequest", "previous terminated container \"app\" in pod \"" + name + "\" not found");
				return;
			}
			if (text == null) {
				status(ex, 400, "BadRequest", "container \"app\" in pod \"" + name + "\" is waiting to start: ContainerCreating");
				return;
			}
			if (query.containsKey("tailLines")) {
				List<String> lines = text.lines().toList();
				int n = Integer.parseInt(query.get("tailLines"));
				text = String.join("\n", lines.subList(Math.max(0, lines.size() - n), lines.size())) + (lines.isEmpty() ? "" : "\n");
			}
			send(ex, 200, "text/plain", text);
			return;
		}
		if ("scale".equals(sub)) {
			scale(ex, kind, method, name, objectPath, body, mergePatch);
			return;
		}
		if (sub != null) {
			status(ex, 404, "NotFound", "the server could not find the requested resource");
			return;
		}
		if ("PATCH".equals(method) && mergePatch) {
			JsonObject o = objects.get(objectPath);
			if (o == null) {
				notFound(ex, kind, name);
				return;
			}
			applied.put(objectPath, body);
			JsonObject result = o.deepCopy();
			mergePatch(result, JsonParser.parseString(body).getAsJsonObject());
			result.getAsJsonObject("metadata").addProperty("resourceVersion", Long.toString(versions.incrementAndGet()));
			objects.put(objectPath, result);
			changed(objectPath, "MODIFIED", result);
			json(ex, 200, withManagedFields(result).toString());
			return;
		}
		switch (method) {
			case "GET" -> {
				JsonObject o = objects.get(objectPath);
				String reply = o == null ? null : withManagedFields(o).toString();
				Runnable then = afterRead.remove(objectPath);
				if (then != null) then.run();
				if (reply == null) notFound(ex, kind, name);
				else json(ex, 200, reply);
			}
			case "PATCH" -> apply(ex, kind, ns, name, objectPath, body, dryRun);
			case "DELETE" -> {
				JsonObject o = objects.get(objectPath);
				if (o == null) {
					notFound(ex, kind, name);
					return;
				}
				if (!dryRun) remove(objectPath);
				json(ex, 200, "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Success\",\"details\":{\"name\":\"" + name + "\"}}");
			}
			default -> status(ex, 405, "MethodNotAllowed", "the server does not allow this method on the requested resource");
		}
	}

	private void apply(HttpExchange ex, Kind kind, String ns, String name, String objectPath, String body, boolean dryRun) throws IOException {
		applied.put(objectPath, body);
		JsonObject patch = JsonParser.parseString(body).getAsJsonObject();
		JsonObject meta = patch.getAsJsonObject("metadata");
		if (meta.has("annotations") && meta.getAsJsonObject("annotations").has("fake/conflict")) {
			status(ex, 409, "Conflict", "Apply failed with 1 conflict: conflict with \"covia-scale\" with subresource \"scale\" using apps/v1: .spec.replicas");
			return;
		}
		if (kind.kind().equals("Deployment") && (!patch.has("spec") || !patch.getAsJsonObject("spec").has("selector"))) {
			json(ex, 422, "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"message\":\"Deployment.apps \\\""
				+ name + "\\\" is invalid: spec.selector: Required value\",\"reason\":\"Invalid\",\"code\":422,"
				+ "\"details\":{\"causes\":[{\"reason\":\"FieldValueRequired\",\"message\":\"Required value\",\"field\":\"spec.selector\"}]}}");
			return;
		}
		JsonObject existing = objects.get(objectPath);
		if (meta.has("resourceVersion") && (existing == null
				|| !existing.getAsJsonObject("metadata").get("resourceVersion").getAsString().equals(meta.get("resourceVersion").getAsString()))) {
			status(ex, 409, "Conflict", "Operation cannot be fulfilled on " + kind.plural() + " \"" + name
				+ "\": the object has been modified; please apply your changes to the latest version and try again");
			return;
		}
		JsonObject result = existing == null ? new JsonObject() : existing.deepCopy();
		merge(result, patch);
		if (kind.kind().equals("Secret")) storeStringData(result);
		JsonObject rm = result.getAsJsonObject("metadata");
		if (ns != null) rm.addProperty("namespace", ns);
		rm.addProperty("uid", "uid-" + name);
		rm.addProperty("resourceVersion", Long.toString(versions.incrementAndGet()));
		if (!rm.has("creationTimestamp")) rm.addProperty("creationTimestamp", CREATED);
		if (!dryRun) {
			objects.put(objectPath, result);
			changed(objectPath, existing == null ? "ADDED" : "MODIFIED", result);
			if (kind.kind().equals("CustomResourceDefinition")) define(result.getAsJsonObject("spec"));
		}
		json(ex, existing == null ? 201 : 200, withManagedFields(result).toString());
	}

	/** Serves the kind a CustomResourceDefinition describes, at its first version. */
	private void define(JsonObject spec) {
		JsonObject names = spec.getAsJsonObject("names");
		Kind kind = new Kind(spec.get("group").getAsString(),
			spec.getAsJsonArray("versions").get(0).getAsJsonObject().get("name").getAsString(),
			names.get("plural").getAsString(), names.get("kind").getAsString(),
			spec.get("scope").getAsString().equals("Namespaced"));
		if (served.stream().noneMatch(k -> k.group().equals(kind.group()) && k.kind().equals(kind.kind()))) served.add(kind);
	}

	/** A Secret's {@code stringData} is write-only: a real server keeps it as {@code data}. */
	private static void storeStringData(JsonObject secret) {
		if (!(secret.remove("stringData") instanceof JsonObject text)) return;
		if (!secret.has("data")) secret.add("data", new JsonObject());
		for (Map.Entry<String, JsonElement> e : text.entrySet()) {
			secret.getAsJsonObject("data").addProperty(e.getKey(),
				Base64.getEncoder().encodeToString(e.getValue().getAsString().getBytes(StandardCharsets.UTF_8)));
		}
	}

	/** The scale subresource: read, or set by merge patch. */
	private void scale(HttpExchange ex, Kind kind, String method, String name, String objectPath, String body,
			boolean mergePatch) throws IOException {
		if (!kind.scalable()) {
			status(ex, 404, "NotFound", "the server could not find the requested resource");
			return;
		}
		JsonObject o = objects.get(objectPath);
		if (o == null) {
			notFound(ex, kind, name);
			return;
		}
		switch (method) {
			case "GET" -> json(ex, 200, scaleOf(o).toString());
			case "PATCH" -> {
				if (!mergePatch) {
					status(ex, 415, "UnsupportedMediaType", "the fake takes only merge patches on scale");
					return;
				}
				applied.put(objectPath + "/scale", body);
				JsonObject patch = JsonParser.parseString(body).getAsJsonObject();
				JsonObject result = o.deepCopy();
				if (!result.has("spec")) result.add("spec", new JsonObject());
				result.getAsJsonObject("spec").add("replicas", patch.getAsJsonObject("spec").get("replicas"));
				result.getAsJsonObject("metadata").addProperty("resourceVersion", Long.toString(versions.incrementAndGet()));
				objects.put(objectPath, result);
				changed(objectPath, "MODIFIED", result);
				json(ex, 200, scaleOf(result).toString());
			}
			default -> status(ex, 405, "MethodNotAllowed", "the server does not allow this method on the requested resource");
		}
	}

	private static JsonObject scaleOf(JsonObject o) {
		JsonObject s = new JsonObject();
		s.addProperty("kind", "Scale");
		s.addProperty("apiVersion", "autoscaling/v1");
		JsonObject meta = new JsonObject();
		meta.add("name", o.getAsJsonObject("metadata").get("name"));
		meta.add("namespace", o.getAsJsonObject("metadata").get("namespace"));
		s.add("metadata", meta);
		JsonObject spec = new JsonObject();
		JsonObject os = o.getAsJsonObject("spec");
		if (os != null && os.has("replicas")) spec.add("replicas", os.get("replicas"));
		s.add("spec", spec);
		return s;
	}

	/**
	 * A watch of the one object a {@code metadata.name} field selector names:
	 * the object as it is now when it changed after the version watched from,
	 * then each change, until {@code timeoutSeconds} pass or the watcher goes.
	 */
	private void watch(HttpExchange ex, Kind kind, String ns, Map<String, String> query) throws IOException {
		String selector = query.getOrDefault("fieldSelector", "");
		if (!selector.startsWith("metadata.name=")) {
			status(ex, 400, "BadRequest", "the fake watches one object, named by a metadata.name field selector");
			return;
		}
		String objectPath = path(kind, ns, selector.substring("metadata.name=".length()));
		long from = Long.parseLong(query.getOrDefault("resourceVersion", "0"));
		long seconds = Long.parseLong(query.getOrDefault("timeoutSeconds", "1800"));
		Watcher w = new Watcher(objectPath, new LinkedBlockingQueue<>());
		watchers.add(w);
		try {
			JsonObject now = objects.get(objectPath);
			if (now != null && Long.parseLong(now.getAsJsonObject("metadata").get("resourceVersion").getAsString()) > from) {
				w.events().add(event("MODIFIED", now));
			}
			ex.getResponseHeaders().set("Content-Type", "application/json");
			ex.sendResponseHeaders(200, 0);
			OutputStream out = ex.getResponseBody();
			Runnable started = onWatch.remove(objectPath);
			if (started != null) started.run();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
			for (long left; (left = deadline - System.nanoTime()) > 0;) {
				String e = w.events().poll(left, TimeUnit.NANOSECONDS);
				if (e == null) break;
				out.write((e + "\n").getBytes(StandardCharsets.UTF_8));
				out.flush();
			}
			out.close();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (IOException watcherGone) {
			// The client stopped watching
		} finally {
			watchers.remove(w);
		}
	}

	/** RFC 7386 merge: objects merge, null removes, anything else replaces. */
	private static void mergePatch(JsonObject into, JsonObject patch) {
		for (Map.Entry<String, JsonElement> e : patch.entrySet()) {
			JsonElement v = e.getValue();
			if (v.isJsonNull()) {
				into.remove(e.getKey());
			} else if (v.isJsonObject() && into.get(e.getKey()) instanceof JsonObject mine) {
				mergePatch(mine, v.getAsJsonObject());
			} else if (v.isJsonObject()) {
				JsonObject fresh = new JsonObject();
				mergePatch(fresh, v.getAsJsonObject());
				into.add(e.getKey(), fresh);
			} else {
				into.add(e.getKey(), v.deepCopy());
			}
		}
	}

	/** A create, refused when the object exists or the body names a version. */
	private void create(HttpExchange ex, Kind kind, String ns, String body, boolean dryRun) throws IOException {
		JsonObject o = JsonParser.parseString(body).getAsJsonObject();
		JsonObject meta = o.getAsJsonObject("metadata");
		String name = meta.get("name").getAsString();
		String objectPath = path(kind, ns, name);
		applied.put(objectPath, body);
		if (meta.has("resourceVersion")) {
			status(ex, 400, "BadRequest", "resourceVersion should not be set on objects to be created");
			return;
		}
		if (kind.kind().equals("Secret")) storeStringData(o);
		if (ns != null) meta.addProperty("namespace", ns);
		meta.addProperty("uid", "uid-" + name);
		meta.addProperty("resourceVersion", Long.toString(versions.incrementAndGet()));
		meta.addProperty("creationTimestamp", CREATED);
		JsonObject before = dryRun ? objects.get(objectPath) : objects.putIfAbsent(objectPath, o);
		if (before != null) {
			String what = kind.group().isEmpty() ? kind.plural() : kind.plural() + "." + kind.group();
			status(ex, 409, "AlreadyExists", what + " \"" + name + "\" already exists");
			return;
		}
		json(ex, 201, withManagedFields(o).toString());
	}

	private static void merge(JsonObject into, JsonObject from) {
		for (Map.Entry<String, JsonElement> e : from.entrySet()) {
			JsonElement mine = into.get(e.getKey());
			if (mine != null && mine.isJsonObject() && e.getValue().isJsonObject()) {
				merge(mine.getAsJsonObject(), e.getValue().getAsJsonObject());
			} else {
				into.add(e.getKey(), e.getValue().deepCopy());
			}
		}
	}

	/** The object as a real server returns it, with its field-ownership bookkeeping: its own, or covia's apply. */
	private static JsonObject withManagedFields(JsonObject o) {
		JsonObject copy = o.deepCopy();
		if (copy.getAsJsonObject("metadata").has("managedFields")) return copy;
		JsonArray managed = new JsonArray();
		JsonObject entry = new JsonObject();
		entry.addProperty("manager", "covia");
		entry.addProperty("operation", "Apply");
		managed.add(entry);
		copy.getAsJsonObject("metadata").add("managedFields", managed);
		return copy;
	}

	private void list(HttpExchange ex, Kind kind, String ns, Map<String, String> query) throws IOException {
		String prefix = kind.namespaced() && ns != null ? path(kind, ns, null) + "/" : null;
		Map<String, String> selector = new LinkedHashMap<>();
		String sel = query.get("labelSelector");
		if (sel != null) for (String term : sel.split(",")) {
			String[] kv = term.split("=", 2);
			selector.put(kv[0], kv[1]);
		}
		// Field selectors on top-level fields, such as an event's type=Warning
		Map<String, String> fields = new LinkedHashMap<>();
		String fsel = query.get("fieldSelector");
		if (fsel != null) for (String term : fsel.split(",")) {
			String[] kv = term.split("=", 2);
			if (!kv[0].contains(".")) fields.put(kv[0], kv[1]);
		}
		List<JsonObject> found = new ArrayList<>();
		List<String> keys = new ArrayList<>(objects.keySet());
		Collections.sort(keys);
		for (String key : keys) {
			JsonObject o = objects.get(key);
			if (!o.get("kind").getAsString().equals(kind.kind())) continue;
			if (prefix != null && !key.startsWith(prefix)) continue;
			if (!matches(o, selector)) continue;
			if (fields.entrySet().stream().anyMatch(f -> !o.has(f.getKey()) || !o.get(f.getKey()).getAsString().equals(f.getValue()))) continue;
			found.add(o);
		}
		// Pages of limit objects, the continue token being where the next page starts
		String next = null;
		int from = query.containsKey("continue") ? Integer.parseInt(query.get("continue")) : 0;
		if (query.containsKey("limit")) {
			int to = Math.min(found.size(), from + Integer.parseInt(query.get("limit")));
			if (to < found.size()) next = Integer.toString(to);
			found = found.subList(Math.min(from, found.size()), to);
		}
		String accept = ex.getRequestHeaders().getFirst("Accept");
		if (accept != null && accept.contains("as=Table")) {
			JsonObject table = new JsonObject();
			table.addProperty("kind", "Table");
			table.addProperty("apiVersion", "meta.k8s.io/v1");
			table.add("metadata", listMeta(next));
			JsonArray defs = new JsonArray();
			defs.add(column("Name", 0));
			if (kind.kind().equals("Pod")) defs.add(column("Status", 0));
			defs.add(column("Age", 0));
			if (kind.kind().equals("Pod")) defs.add(column("IP", 1));
			table.add("columnDefinitions", defs);
			JsonArray rows = new JsonArray();
			for (JsonObject o : found) {
				JsonArray cells = new JsonArray();
				cells.add(o.getAsJsonObject("metadata").get("name").getAsString());
				if (kind.kind().equals("Pod")) {
					cells.add(o.has("status") ? o.getAsJsonObject("status").get("phase").getAsString() : "Unknown");
				}
				cells.add("5d");
				if (kind.kind().equals("Pod")) cells.add("10.0.0.1");
				JsonObject row = new JsonObject();
				row.add("cells", cells);
				JsonObject partial = new JsonObject();
				partial.addProperty("kind", "PartialObjectMetadata");
				JsonObject pm = new JsonObject();
				pm.addProperty("name", o.getAsJsonObject("metadata").get("name").getAsString());
				if (o.getAsJsonObject("metadata").has("namespace")) pm.add("namespace", o.getAsJsonObject("metadata").get("namespace"));
				partial.add("metadata", pm);
				row.add("object", partial);
				rows.add(row);
			}
			table.add("rows", rows);
			json(ex, 200, table.toString());
			return;
		}
		JsonObject list = new JsonObject();
		list.addProperty("kind", kind.kind() + "List");
		list.addProperty("apiVersion", kind.group().isEmpty() ? kind.version() : kind.group() + "/" + kind.version());
		list.add("metadata", listMeta(next));
		JsonArray items = new JsonArray();
		for (JsonObject o : found) {
			JsonObject item = withManagedFields(o);
			item.remove("kind");
			item.remove("apiVersion");
			items.add(item);
		}
		list.add("items", items);
		json(ex, 200, list.toString());
	}

	private static JsonObject listMeta(String next) {
		JsonObject meta = new JsonObject();
		if (next != null) meta.addProperty("continue", next);
		return meta;
	}

	private static JsonObject column(String name, int priority) {
		JsonObject c = new JsonObject();
		c.addProperty("name", name);
		c.addProperty("type", "string");
		c.addProperty("priority", priority);
		return c;
	}

	private static boolean matches(JsonObject o, Map<String, String> selector) {
		if (selector.isEmpty()) return true;
		JsonObject meta = o.getAsJsonObject("metadata");
		JsonObject labels = meta.has("labels") ? meta.getAsJsonObject("labels") : new JsonObject();
		for (Map.Entry<String, String> e : selector.entrySet()) {
			if (!labels.has(e.getKey()) || !labels.get(e.getKey()).getAsString().equals(e.getValue())) return false;
		}
		return true;
	}

	private static Map<String, String> query(String raw) {
		Map<String, String> out = new LinkedHashMap<>();
		if (raw == null) return out;
		for (String pair : raw.split("&")) {
			String[] kv = pair.split("=", 2);
			out.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
		}
		return out;
	}

	private static void notFound(HttpExchange ex, Kind kind, String name) throws IOException {
		String what = kind.group().isEmpty() ? kind.plural() : kind.plural() + "." + kind.group();
		status(ex, 404, "NotFound", what + " \"" + name + "\" not found");
	}

	private static void status(HttpExchange ex, int code, String reason, String message) throws IOException {
		JsonObject s = new JsonObject();
		s.addProperty("kind", "Status");
		s.addProperty("apiVersion", "v1");
		s.addProperty("status", "Failure");
		s.addProperty("message", message);
		s.addProperty("reason", reason);
		s.addProperty("code", code);
		json(ex, code, s.toString());
	}

	private static void json(HttpExchange ex, int code, String body) throws IOException {
		send(ex, code, "application/json", body);
	}

	private static void send(HttpExchange ex, int code, String type, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", type);
		ex.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
		if (bytes.length > 0) try (OutputStream out = ex.getResponseBody()) {
			out.write(bytes);
		}
	}

	@Override
	public void close() {
		server.stop(0);
		executor.shutdownNow();
	}
}
