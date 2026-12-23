package covia.adapter.kubernetes;

import static covia.adapter.kubernetes.KubeObject.conditionOf;
import static covia.adapter.kubernetes.KubeObject.controllerOf;
import static covia.adapter.kubernetes.KubeObject.created;
import static covia.adapter.kubernetes.KubeObject.isSo;
import static covia.adapter.kubernetes.KubeObject.isTrue;
import static covia.adapter.kubernetes.KubeObject.list;
import static covia.adapter.kubernetes.KubeObject.map;
import static covia.adapter.kubernetes.KubeObject.millis;
import static covia.adapter.kubernetes.KubeObject.name;
import static covia.adapter.kubernetes.KubeObject.namespace;
import static covia.adapter.kubernetes.KubeObject.num;
import static covia.adapter.kubernetes.KubeObject.str;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;

/**
 * What is wrong in a {@link Survey}, judged as an operations team would judge
 * it: from each object's state, not from a stream of changes, so a fault is
 * reported on every review until it is fixed.
 *
 * <p>A finding is either a problem or in progress. Something heading towards
 * its desired state is in progress until {@link #GRACE_SECONDS} (Kubernetes'
 * default progress deadline for a Deployment) have passed, and then a
 * problem. What does not clear by itself is a problem at once: a pod failing
 * outright ({@link Readiness#failingOutright}), a Deployment past its
 * progress deadline, a failed Job that no later run of its CronJob has made
 * good, a lost volume, a Service with nothing to serve, a node that is not
 * ready, under pressure or cordoned, and a pod stuck terminating. Restarts and
 * Warning events are the past-tense findings bounded by {@code since}.</p>
 */
final class Health {

	/** How long something may be heading towards its desired state before it is a problem. */
	static final long GRACE_SECONDS = 600;
	static final int MAX_PODS_DESCRIBED = 5;
	/** Most problems, and most things in progress, in one result. */
	static final int MAX_FINDINGS = 50;
	static final int MAX_WARNINGS = 50;

	static final String DEFAULT_CLASS_ANNOTATION = "storageclass.kubernetes.io/is-default-class";
	static final String SERVICE_NAME_LABEL = "kubernetes.io/service-name";
	static final String TEMPLATE_HASH_LABEL = "pod-template-hash";
	static final List<String> NODE_PRESSURES = List.of("MemoryPressure", "DiskPressure", "PIDPressure", "NetworkUnavailable");

	public static final String STUCK_TERMINATING = "stuck terminating for %s";
	public static final String PODS_STUCK = "pods stuck terminating";
	public static final String PODS_RESTARTED = "pods restarted in the last %s";
	public static final String RESTARTED = "container %s restarted %s ago after %s, %d restarts in all";
	public static final String PODS_CANNOT_RUN = "pods that cannot run";
	public static final String FAILED = "failed";
	public static final String VOLUME_LOST = "its volume is lost";
	public static final String WAITING_FOR_VOLUME = "waiting for a volume (%s)";
	public static final String NO_SUCH_CLASS = "waiting for a volume from storage class %s, which does not exist";
	public static final String NO_LB_ADDRESS = "its load balancer has no address yet";
	public static final String NO_ENDPOINTS = "no ready endpoints";
	public static final String SCALED_TO_NOTHING = "no ready endpoints: %s, which it serves, is scaled to 0";
	public static final String NO_MATCHING_PODS = "no ready endpoints: no pod matches its selector %s";
	public static final String MATCHING_NOT_READY = "no ready endpoints: its %d pods matching %s are not ready";
	public static final String NOT_ENDPOINTS = "no ready endpoints: its %d pods matching %s are ready but not among its endpoints";
	public static final String NO_SUCH_PORT = "no usable endpoints: its ready pods matching %s have no container port named %s";
	public static final String NODE_NOT_READY = "not ready";
	public static final String CORDONED = "cordoned";
	public static final String MORE_PODS = "and %d more";
	public static final String NOTE_NONE = "No problems found: checked %s.";
	public static final String NOTE_MORE_FINDINGS = " Showing %d of %d %s; name a namespace to see the rest.";
	public static final String NOTE_MORE_WARNINGS = " Showing the %d newest of %d Warning events.";
	public static final String NOTE_UNCHECKED = " Some objects could not be read, so they were not checked; see unchecked.";

	/** Kinds judged with their pods, by the part that holds them. */
	private static final Map<Survey.Part, ResourceType> WORKLOADS = new LinkedHashMap<>();
	static {
		for (Survey.Part p : List.of(Survey.DEPLOYMENTS, Survey.STATEFUL_SETS, Survey.DAEMON_SETS)) {
			WORKLOADS.put(p, new ResourceType(p.group(), "v1", p.kind(), p.plural(), "", List.of(), true, false));
		}
	}

	enum Level { PROBLEM, IN_PROGRESS }

	/**
	 * One thing found wrong or still in progress.
	 *
	 * @param namespace  Null for a cluster-wide object
	 * @param owner      What controls it, such as {@code CronJob nightly}, when that was not judged instead
	 * @param forSeconds How long it has been so, when known
	 * @param pods       Its pods that explain it, as {@code name (why)}
	 */
	record Finding(Level level, String kind, String namespace, String name, String owner, String problem,
			Long forSeconds, List<String> pods) {

		AMap<AString, ACell> toCell() {
			AMap<AString, ACell> m = Maps.of(KubeFields.KIND, Strings.create(kind));
			if (namespace != null) m = m.assoc(KubeFields.NAMESPACE, Strings.create(namespace));
			m = m.assoc(KubeFields.NAME, Strings.create(name));
			if (owner != null) m = m.assoc(KubeFields.OWNER, Strings.create(owner));
			m = m.assoc(KubeFields.PROBLEM, Strings.create(problem));
			if (forSeconds != null) m = m.assoc(KubeFields.FOR, Strings.create(Text.age(forSeconds)));
			return pods.isEmpty() ? m : m.assoc(KubeFields.PODS, KubeObject.cells(pods));
		}
	}

	/** One Warning event, as the cluster recorded it. */
	record Warning(String object, String reason, String message, long count, String last, long at) {

		AMap<AString, ACell> toCell() {
			AMap<AString, ACell> m = Maps.of(KubeFields.OBJECT, Strings.create(object));
			if (reason != null) m = m.assoc(KubeFields.REASON, Strings.create(reason));
			if (message != null) m = m.assoc(KubeFields.MESSAGE, Strings.create(message));
			return m.assoc(KubeFields.COUNT, CVMLong.create(count)).assoc(KubeFields.LAST, Strings.create(last));
		}
	}

	/**
	 * What a survey found.
	 *
	 * @param now          When it was judged, in milliseconds since the epoch
	 * @param sinceSeconds How far back restarts and Warning events were counted
	 * @param warnings     The newest Warning events within {@code sinceSeconds}, at most {@link #MAX_WARNINGS}
	 * @param warningTotal How many Warning events there were within {@code sinceSeconds}
	 * @param checked      How many objects of each sort were judged, for the sorts that were read
	 */
	record Report(long now, long sinceSeconds, List<Finding> findings, List<Warning> warnings, int warningTotal,
			Map<AString, Long> checked) {

		List<Finding> at(Level level) {
			return findings.stream().filter(f -> f.level() == level).toList();
		}
	}

	private final Survey survey;
	private final long now;
	private final long cutoff;
	private final long sinceSeconds;
	private final Map<Survey.Part, Map<String, AMap<AString, ACell>>> workloads = new LinkedHashMap<>();
	private final Map<String, AMap<AString, ACell>> jobs;
	private final Map<String, AMap<AString, ACell>> cronJobs;
	private final List<Finding> out = new ArrayList<>();

	private Health(Survey survey, long now, long sinceSeconds) {
		this.survey = survey;
		this.now = now;
		this.sinceSeconds = sinceSeconds;
		this.cutoff = sinceSeconds >= now / 1000 ? Long.MIN_VALUE : now - sinceSeconds * 1000;
		for (Survey.Part part : WORKLOADS.keySet()) workloads.put(part, index(part));
		this.jobs = index(Survey.JOBS);
		this.cronJobs = index(Survey.CRON_JOBS);
	}

	/**
	 * Judges {@code survey} at {@code now} (milliseconds since the epoch), with
	 * restarts and Warning events counted from {@code sinceSeconds} before it.
	 */
	static Report judge(Survey survey, long now, long sinceSeconds) {
		return new Health(survey, now, sinceSeconds).report();
	}

	private Report report() {
		Map<String, String> replicaSetOwners = new HashMap<>();
		for (AMap<AString, ACell> rs : survey.of(Survey.REPLICA_SETS)) {
			ACell ref = controllerOf(rs);
			if ("Deployment".equals(str(ref, "kind"))) replicaSetOwners.put(key(rs), str(ref, "name"));
		}

		// Each pod under the workload it belongs to, so a broken workload is one finding with its pods
		Map<String, List<ACell>> podsOf = new HashMap<>();
		record Loose(ACell pod, String owner) {}
		List<Loose> loose = new ArrayList<>();
		for (AMap<AString, ACell> pod : survey.of(Survey.PODS)) {
			ACell ref = controllerOf(pod);
			String kind = str(ref, "kind");
			String owner = str(ref, "name");
			if ("ReplicaSet".equals(kind)) {
				String d = replicaSetOwners.get(namespace(pod) + "/" + owner);
				if (d == null) d = deploymentByTemplateHash(pod, owner);
				if (d != null && judged("Deployment", namespace(pod) + "/" + d)) {
					kind = "Deployment";
					owner = d;
				}
			}
			String key = namespace(pod) + "/" + owner;
			if (judged(kind, key)) podsOf.computeIfAbsent(kind + " " + key, k -> new ArrayList<>()).add(pod);
			else loose.add(new Loose(pod, ownerName(pod)));
		}

		Function<String, List<ACell>> pods = k -> podsOf.getOrDefault(k, List.of());
		for (var type : WORKLOADS.entrySet()) {
			for (var w : workloads.get(type.getKey()).entrySet()) {
				workload(type.getValue(), w.getValue(), pods.apply(type.getValue().kind() + " " + w.getKey()));
			}
		}
		for (var j : jobs.entrySet()) job(j.getValue(), pods.apply("Job " + j.getKey()));
		for (Loose l : loose) pod(l.pod(), l.owner());
		claims();
		services();
		nodes();

		out.sort(Comparator.comparing((Finding f) -> f.namespace() == null ? "" : f.namespace())
			.thenComparing(Finding::kind).thenComparing(Finding::name));
		List<Warning> warnings = warnings();
		return new Report(now, sinceSeconds, out, warnings.subList(0, Math.min(MAX_WARNINGS, warnings.size())),
			warnings.size(), checked());
	}

	/** Whether {@code key} is a workload or Job of {@code kind} that was read, so its pods are judged with it. */
	private boolean judged(String kind, String key) {
		if ("Job".equals(kind)) return jobs.containsKey(key);
		for (var w : workloads.entrySet()) if (w.getKey().kind().equals(kind)) return w.getValue().containsKey(key);
		return false;
	}

	private Map<AString, Long> checked() {
		Map<AString, Long> checked = new LinkedHashMap<>();
		count(checked, KubeFields.WORKLOADS, Survey.DEPLOYMENTS, Survey.STATEFUL_SETS, Survey.DAEMON_SETS);
		count(checked, KubeFields.JOBS, Survey.JOBS);
		count(checked, KubeFields.PODS, Survey.PODS);
		count(checked, KubeFields.NODES, Survey.NODES);
		count(checked, KubeFields.CLAIMS, Survey.CLAIMS);
		count(checked, KubeFields.SERVICES, Survey.SERVICES);
		return checked;
	}

	private void count(Map<AString, Long> checked, AString sort, Survey.Part... parts) {
		for (Survey.Part p : parts) if (survey.wasRead(p)) checked.merge(sort, (long) survey.of(p).size(), Long::sum);
	}

	// ------------------------------------------------------------ workloads and pods

	/** A Deployment, StatefulSet or DaemonSet, judged with its pods. */
	private void workload(ResourceType type, AMap<AString, ACell> object, List<ACell> pods) {
		List<ACell> live = new ArrayList<>();
		List<ACell> replacing = new ArrayList<>();
		List<String> stuck = new ArrayList<>();
		for (ACell pod : pods) {
			if (terminating(pod)) {
				Long s = stuckFor(pod);
				if (s != null) stuck.add(describe(pod, STUCK_TERMINATING.formatted(Text.age(s))));
				else replacing.add(pod);
			} else if (!finished(pod)) {
				live.add(pod);
			}
		}
		List<String> outright = new ArrayList<>();
		List<String> notReady = new ArrayList<>();
		List<String> restarted = new ArrayList<>();
		for (ACell pod : live) {
			String hard = Readiness.failingOutright(pod);
			String problem = hard != null ? hard : Readiness.podProblem(pod);
			if (hard != null) outright.add(describe(pod, hard));
			else if (problem != null) notReady.add(describe(pod, problem));
			else {
				String r = restarts(pod);
				if (r != null) restarted.add(describe(pod, r));
			}
		}
		Readiness.Verdict verdict = Readiness.judge(Readiness.Goal.READY, type, object);
		boolean met = verdict.state() == Readiness.State.MET;
		if (met && outright.isEmpty() && stuck.isEmpty()) {
			if (!restarted.isEmpty()) {
				find(Level.PROBLEM, type.kind(), object, null, PODS_RESTARTED.formatted(Text.duration(sinceSeconds)), null, restarted);
			}
			return;
		}
		Long forSeconds = met ? null : waitingFor(type, object, live, replacing);
		boolean certain = verdict.state() == Readiness.State.FAILED || !outright.isEmpty() || !stuck.isEmpty();
		List<String> described = new ArrayList<>(outright);
		described.addAll(notReady);
		described.addAll(stuck);
		described.addAll(restarted);
		find(certain ? Level.PROBLEM : graced(forSeconds), type.kind(), object, null,
			!met ? verdict.detail() : outright.isEmpty() ? PODS_STUCK : PODS_CANNOT_RUN, forSeconds, described);
	}

	/**
	 * How long a workload has been short of its desired state, counted from
	 * the first of these that is known: its longest-unready pod; a pod of it
	 * being replaced; a Deployment's last progress; the last change recorded
	 * on the object, by anyone, its controller's status updates included.
	 */
	private Long waitingFor(ResourceType type, ACell object, List<ACell> live, List<ACell> replacing) {
		Long since = earliest(live.stream().filter(p -> Readiness.podProblem(p) != null).map(Health::unreadySince).toList());
		if (since == null) since = earliest(replacing.stream().map(Health::deletionAsked).toList());
		if (since == null && type.kind().equals("Deployment")) {
			since = millis(str(conditionOf(object, "Progressing"), "lastUpdateTime"));
		}
		if (since == null) {
			for (ACell change : list(object, "metadata", "managedFields")) {
				Long t = millis(str(change, "time"));
				if (t != null && (since == null || t > since)) since = t;
			}
		}
		return ageOf(since);
	}

	private void job(AMap<AString, ACell> job, List<ACell> pods) {
		String owner = ownerName(job);
		if (isSo(job, "Failed")) {
			ACell failed = conditionOf(job, "Failed");
			if (madeGood(job, failed)) return;
			find(Level.PROBLEM, "Job", job, owner, FAILED + Readiness.reasonOf(failed), ageOf(millis(str(failed, "lastTransitionTime"))), List.of());
			return;
		}
		if (isSo(job, "Complete")) return;
		List<String> outright = new ArrayList<>();
		for (ACell pod : pods) {
			if (terminating(pod) || finished(pod)) continue;
			String hard = Readiness.failingOutright(pod);
			if (hard != null) outright.add(describe(pod, hard));
		}
		if (!outright.isEmpty()) find(Level.PROBLEM, "Job", job, owner, PODS_CANNOT_RUN, null, outright);
	}

	/** Whether the CronJob that made a failed Job has succeeded since, so the Job is only kept as history. */
	private boolean madeGood(AMap<AString, ACell> job, ACell failed) {
		ACell ref = controllerOf(job);
		if (!"CronJob".equals(str(ref, "kind"))) return false;
		Long success = millis(str(cronJobs.get(namespace(job) + "/" + str(ref, "name")), "status", "lastSuccessfulTime"));
		Long failure = millis(str(failed, "lastTransitionTime"));
		return success != null && failure != null && success > failure;
	}

	/** A pod not judged as part of a workload: its own, or one whose owner was not read. */
	private void pod(ACell pod, String owner) {
		if (terminating(pod)) {
			Long s = stuckFor(pod);
			if (s != null) find(Level.PROBLEM, "Pod", pod, owner, STUCK_TERMINATING.formatted(Text.age(s)), s, List.of());
			return;
		}
		String phase = str(pod, "status", "phase");
		if ("Succeeded".equals(phase)) return;
		if ("Failed".equals(phase)) {
			// An eviction or another refusal by the node says why on the pod itself, a failed container on the container
			String why = Readiness.reasonOf(map(pod, "status"));
			find(Level.PROBLEM, "Pod", pod, owner, FAILED + (why.isEmpty() ? " (" + Readiness.podProblem(pod) + ")" : why), null, List.of());
			return;
		}
		String problem = Readiness.podProblem(pod);
		if (problem == null) {
			String r = restarts(pod);
			if (r != null) find(Level.PROBLEM, "Pod", pod, owner, r, null, List.of());
			return;
		}
		Long forSeconds = ageOf(unreadySince(pod));
		find(Readiness.failingOutright(pod) != null ? Level.PROBLEM : graced(forSeconds), "Pod", pod, owner, problem, forSeconds, List.of());
	}

	/** {@code "container web restarted 4m ago after OOMKilled, 3 restarts in all"} for containers restarted within {@code since}; else null. */
	private String restarts(ACell pod) {
		List<String> parts = new ArrayList<>();
		for (ACell s : list(pod, "status", "containerStatuses")) {
			Long finished = millis(str(s, "lastState", "terminated", "finishedAt"));
			if (finished == null || finished < cutoff) continue;
			String reason = str(s, "lastState", "terminated", "reason");
			long code = num(s, -1, "lastState", "terminated", "exitCode");
			String how = (reason == null ? "exit" : reason) + (code < 0 || "Completed".equals(reason) ? "" : " (exit code " + code + ")");
			parts.add(RESTARTED.formatted(str(s, "name"), Text.age(ageOf(finished)), how, num(s, 0, "restartCount")));
		}
		return parts.isEmpty() ? null : String.join("; ", parts);
	}

	// ------------------------------------------------------------ claims, services, nodes

	private void claims() {
		Map<String, AMap<AString, ACell>> classes = new HashMap<>();
		String defaultClass = null;
		for (AMap<AString, ACell> c : survey.of(Survey.STORAGE_CLASSES)) {
			classes.put(name(c), c);
			if ("true".equals(str(c, "metadata", "annotations", DEFAULT_CLASS_ANNOTATION))) defaultClass = name(c);
		}
		boolean classesKnown = survey.covers(Survey.STORAGE_CLASSES, null);
		for (AMap<AString, ACell> claim : survey.of(Survey.CLAIMS)) {
			String phase = str(claim, "status", "phase");
			if ("Lost".equals(phase)) {
				find(Level.PROBLEM, "PersistentVolumeClaim", claim, null, VOLUME_LOST, null, List.of());
				continue;
			}
			if (phase != null && !"Pending".equals(phase)) continue;
			// A claim whose class binds on first use waits for a pod, and a pod waiting on it is reported itself
			String problem;
			if (KubeObject.at(claim, "spec", "storageClassName") instanceof AString s && s.isEmpty()) {
				problem = WAITING_FOR_VOLUME.formatted("no storage class");
			} else {
				String named = str(claim, "spec", "storageClassName");
				String className = named != null ? named : defaultClass;
				if (className == null || !classesKnown) continue;
				AMap<AString, ACell> cls = classes.get(className);
				if (cls == null) {
					problem = NO_SUCH_CLASS.formatted(className);
				} else if ("WaitForFirstConsumer".equals(str(cls, "volumeBindingMode"))) {
					continue;
				} else {
					problem = WAITING_FOR_VOLUME.formatted("storage class " + className);
				}
			}
			Long forSeconds = ageOf(created(claim));
			find(graced(forSeconds), "PersistentVolumeClaim", claim, null, problem, forSeconds, List.of());
		}
	}

	/** Something wrong with a Service, how long it has been so when known, and whether it will not clear by itself. */
	private record Issue(String problem, Long forSeconds, boolean certain) {
		Level level() {
			return certain ? Level.PROBLEM : graced(forSeconds);
		}
	}

	private void services() {
		// Ready endpoints of each Service, and those of them in a slice that has ports
		Map<String, Integer> ready = new HashMap<>();
		Map<String, Integer> withPorts = new HashMap<>();
		for (AMap<AString, ACell> slice : survey.of(Survey.ENDPOINT_SLICES)) {
			String service = str(slice, "metadata", "labels", SERVICE_NAME_LABEL);
			if (service == null) continue;
			int n = 0;
			for (ACell endpoint : list(slice, "endpoints")) {
				// An endpoint is ready unless it says it is not
				if (KubeObject.at(endpoint, "conditions", "ready") == null || isTrue(endpoint, "conditions", "ready")) n++;
			}
			ready.merge(namespace(slice) + "/" + service, n, Integer::sum);
			if (!list(slice, "ports").isEmpty()) withPorts.merge(namespace(slice) + "/" + service, n, Integer::sum);
		}
		for (AMap<AString, ACell> svc : survey.of(Survey.SERVICES)) {
			String type = str(svc, "spec", "type");
			if ("ExternalName".equals(type)) continue;
			List<Issue> issues = new ArrayList<>();
			if ("LoadBalancer".equals(type) && list(svc, "status", "loadBalancer", "ingress").isEmpty()) {
				issues.add(new Issue(NO_LB_ADDRESS, ageOf(created(svc)), false));
			}
			AMap<AString, ACell> selector = map(svc, "spec", "selector");
			if (!selector.isEmpty() && survey.covers(Survey.ENDPOINT_SLICES, namespace(svc))) {
				int endpoints = ready.getOrDefault(key(svc), 0);
				boolean usable = list(svc, "spec", "ports").isEmpty() ? endpoints > 0 : withPorts.getOrDefault(key(svc), 0) > 0;
				if (endpoints == 0) issues.add(noEndpoints(svc, selector));
				else if (!usable) issues.add(new Issue(NO_SUCH_PORT.formatted(LabelSelector.text(selector), namedPorts(svc)), null, true));
			}
			if (issues.isEmpty()) continue;
			boolean problem = issues.stream().anyMatch(i -> i.level() == Level.PROBLEM);
			Long longest = issues.stream().map(Issue::forSeconds).filter(Objects::nonNull).max(Long::compare).orElse(null);
			find(problem ? Level.PROBLEM : Level.IN_PROGRESS, "Service", svc, null,
				String.join("; ", issues.stream().map(Issue::problem).toList()), longest, List.of());
		}
	}

	/** Why a Service has no ready endpoints: its workload is scaled to 0, nothing matches, or what matches is not ready. */
	private Issue noEndpoints(ACell svc, AMap<AString, ACell> selector) {
		String ns = namespace(svc);
		String text = LabelSelector.text(selector);
		if (!survey.covers(Survey.PODS, ns)) return new Issue(NO_ENDPOINTS, null, true);
		List<ACell> matching = new ArrayList<>();
		for (AMap<AString, ACell> pod : survey.of(Survey.PODS)) {
			if (ns.equals(namespace(pod)) && !terminating(pod) && !finished(pod)
					&& LabelSelector.matches(selector, map(pod, "metadata", "labels"))) matching.add(pod);
		}
		if (matching.isEmpty()) {
			for (Survey.Part part : List.of(Survey.DEPLOYMENTS, Survey.STATEFUL_SETS)) {
				for (AMap<AString, ACell> w : workloads.get(part).values()) {
					if (ns.equals(namespace(w)) && num(w, 1, "spec", "replicas") == 0
							&& LabelSelector.matches(selector, map(w, "spec", "template", "metadata", "labels"))) {
						return new Issue(SCALED_TO_NOTHING.formatted(part.kind() + " " + name(w)), null, true);
					}
				}
			}
			return new Issue(NO_MATCHING_PODS.formatted(text), null, true);
		}
		List<ACell> readyPods = matching.stream().filter(p -> Readiness.podProblem(p) == null).toList();
		if (readyPods.isEmpty()) {
			return new Issue(MATCHING_NOT_READY.formatted(matching.size(), text),
				ageOf(earliest(matching.stream().map(Health::unreadySince).toList())), false);
		}
		return new Issue(NOT_ENDPOINTS.formatted(readyPods.size(), text),
			ageOf(earliest(readyPods.stream().map(Health::changedReadiness).toList())), false);
	}

	/** The container port names a Service sends to, which Kubernetes looks up in each pod. */
	private static String namedPorts(ACell svc) {
		Set<String> names = new TreeSet<>();
		for (ACell port : list(svc, "spec", "ports")) {
			String target = str(port, "targetPort");
			if (target != null) names.add(target);
		}
		return String.join(" or ", names);
	}

	private void nodes() {
		for (AMap<AString, ACell> node : survey.of(Survey.NODES)) {
			List<String> issues = new ArrayList<>();
			Long forSeconds = null;
			if (!isSo(node, "Ready")) {
				ACell ready = conditionOf(node, "Ready");
				issues.add(NODE_NOT_READY + Readiness.reasonOf(ready));
				forSeconds = ageOf(millis(str(ready, "lastTransitionTime")));
			}
			for (String pressure : NODE_PRESSURES) {
				if (isSo(node, pressure)) issues.add(pressure + Readiness.reasonOf(conditionOf(node, pressure)));
			}
			if (isTrue(node, "spec", "unschedulable")) issues.add(CORDONED);
			if (!issues.isEmpty()) find(Level.PROBLEM, "Node", node, null, String.join("; ", issues), forSeconds, List.of());
		}
	}

	// ------------------------------------------------------------ warnings

	private List<Warning> warnings() {
		List<Warning> found = new ArrayList<>();
		for (AMap<AString, ACell> e : survey.of(Survey.EVENTS)) {
			if (!"Warning".equals(str(e, "type"))) continue;
			// Events written through events.k8s.io carry eventTime and series instead of lastTimestamp
			String last = firstOf(str(e, "series", "lastObservedTime"), str(e, "lastTimestamp"), str(e, "eventTime"),
				str(e, "metadata", "creationTimestamp"));
			Long at = millis(last);
			if (at == null || at < cutoff) continue;
			String ns = str(e, "involvedObject", "namespace");
			String object = str(e, "involvedObject", "kind") + " " + (ns == null ? "" : ns + "/") + str(e, "involvedObject", "name");
			long count = Math.max(1, Math.max(num(e, 0, "series", "count"), num(e, 0, "count")));
			String message = str(e, "message");
			found.add(new Warning(object, str(e, "reason"), message == null ? null : Readiness.clip(message), count, last, at));
		}
		found.sort(Comparator.comparingLong(Warning::at).reversed().thenComparing(Warning::object));
		return found;
	}

	// ------------------------------------------------------------ the result

	/** The health operation's fields after the cluster's name and the scope. */
	static AMap<AString, ACell> render(Survey survey, Report report) {
		AMap<AString, ACell> checked = Maps.empty();
		List<String> counted = new ArrayList<>();
		for (var e : report.checked().entrySet()) {
			checked = checked.assoc(e.getKey(), CVMLong.create(e.getValue()));
			counted.add(e.getValue() + " " + e.getKey());
		}
		AVector<ACell> warnings = Vectors.empty();
		for (Warning w : report.warnings()) warnings = warnings.conj(w.toCell());
		List<Finding> problems = report.at(Level.PROBLEM);
		List<Finding> inProgress = report.at(Level.IN_PROGRESS);

		StringBuilder note = new StringBuilder();
		if (report.findings().isEmpty() && !counted.isEmpty()) note.append(NOTE_NONE.formatted(Text.series(counted)));
		if (problems.size() > MAX_FINDINGS) note.append(NOTE_MORE_FINDINGS.formatted(MAX_FINDINGS, problems.size(), "problems"));
		if (inProgress.size() > MAX_FINDINGS) note.append(NOTE_MORE_FINDINGS.formatted(MAX_FINDINGS, inProgress.size(), "in progress"));
		if (report.warningTotal() > report.warnings().size()) {
			note.append(NOTE_MORE_WARNINGS.formatted(report.warnings().size(), report.warningTotal()));
		}
		if (!survey.unchecked().isEmpty()) note.append(NOTE_UNCHECKED);

		AMap<AString, ACell> result = Maps.of(
			KubeFields.CHECKED_AT, Strings.create(Instant.ofEpochMilli(report.now()).toString()),
			KubeFields.SINCE, Strings.create(Text.duration(report.sinceSeconds())),
			KubeFields.CHECKED, checked,
			KubeFields.PROBLEMS, cells(problems),
			KubeFields.IN_PROGRESS, cells(inProgress),
			KubeFields.WARNINGS, warnings);
		if (!note.isEmpty()) result = result.assoc(KubeFields.NOTE, Strings.create(note.toString().strip()));
		return survey.addUnchecked(result);
	}

	private static AVector<ACell> cells(List<Finding> findings) {
		AVector<ACell> v = Vectors.empty();
		for (Finding f : findings.subList(0, Math.min(MAX_FINDINGS, findings.size()))) v = v.conj(f.toCell());
		return v;
	}

	// ------------------------------------------------------------ helpers

	private void find(Level level, String kind, ACell object, String owner, String problem, Long forSeconds, List<String> pods) {
		out.add(new Finding(level, kind, namespace(object), name(object), owner, problem, forSeconds, shown(pods)));
	}

	/** A pod as a finding or a failed wait names it: {@code name (why)}. */
	static String describe(ACell pod, String why) {
		return name(pod) + " (" + why + ")";
	}

	/** The first few of {@code pods}, and how many more there are. */
	static List<String> shown(List<String> pods) {
		if (pods.size() <= MAX_PODS_DESCRIBED) return List.copyOf(pods);
		List<String> shown = new ArrayList<>(pods.subList(0, MAX_PODS_DESCRIBED));
		shown.add(MORE_PODS.formatted(pods.size() - MAX_PODS_DESCRIBED));
		return shown;
	}

	private static Level graced(Long forSeconds) {
		return forSeconds != null && forSeconds > GRACE_SECONDS ? Level.PROBLEM : Level.IN_PROGRESS;
	}

	private Long ageOf(Long since) {
		return since == null ? null : Math.max(0, (now - since) / 1000);
	}

	private static Long earliest(List<Long> times) {
		return times.stream().filter(Objects::nonNull).min(Long::compare).orElse(null);
	}

	private Map<String, AMap<AString, ACell>> index(Survey.Part part) {
		Map<String, AMap<AString, ACell>> m = new LinkedHashMap<>();
		for (AMap<AString, ACell> o : survey.of(part)) m.put(key(o), o);
		return m;
	}

	private static String key(ACell object) {
		return namespace(object) + "/" + name(object);
	}

	/** {@code "CronJob nightly"} for an object with a controller, else null. */
	private static String ownerName(ACell object) {
		ACell ref = controllerOf(object);
		return ref == null ? null : str(ref, "kind") + " " + str(ref, "name");
	}

	/**
	 * The Deployment a ReplicaSet's pod belongs to by naming alone, when the
	 * ReplicaSets were not read: a Deployment names each of its ReplicaSets
	 * after itself and the pod template's hash, which its pods carry as a label.
	 */
	private static String deploymentByTemplateHash(ACell pod, String replicaSet) {
		String hash = str(pod, "metadata", "labels", TEMPLATE_HASH_LABEL);
		if (hash == null || !replicaSet.endsWith("-" + hash)) return null;
		return replicaSet.substring(0, replicaSet.length() - hash.length() - 1);
	}

	private static boolean terminating(ACell pod) {
		return str(pod, "metadata", "deletionTimestamp") != null;
	}

	private static boolean finished(ACell pod) {
		String phase = str(pod, "status", "phase");
		return "Succeeded".equals(phase) || "Failed".equals(phase);
	}

	/** How long a terminating pod has outlived its grace period, once that exceeds {@link #GRACE_SECONDS}; else null. */
	private Long stuckFor(ACell pod) {
		Long over = ageOf(millis(str(pod, "metadata", "deletionTimestamp")));
		return over != null && over > GRACE_SECONDS ? over : null;
	}

	/** When a terminating pod was told to stop: its deletion time is the end of the grace period that began then. */
	private static Long deletionAsked(ACell pod) {
		Long deadline = millis(str(pod, "metadata", "deletionTimestamp"));
		return deadline == null ? null : deadline - num(pod, 0, "metadata", "deletionGracePeriodSeconds") * 1000;
	}

	/** When a pod stopped being ready, or was created when it never was. */
	private static Long unreadySince(ACell pod) {
		return isSo(pod, "Ready") ? created(pod) : changedReadiness(pod);
	}

	/** When a pod last became ready or stopped being so; when it was created, if it does not say. */
	private static Long changedReadiness(ACell pod) {
		Long t = millis(str(conditionOf(pod, "Ready"), "lastTransitionTime"));
		return t != null ? t : created(pod);
	}

	private static String firstOf(String... values) {
		for (String v : values) if (v != null) return v;
		return null;
	}
}
