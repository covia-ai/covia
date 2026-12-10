package covia.adapter.kubernetes;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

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
 * progress deadline, a failed Job, a lost volume, a Service with nothing to
 * serve, a node that is not ready, under pressure or cordoned, and a pod
 * stuck terminating. Restarts and Warning events are the past-tense findings
 * bounded by {@code since}.</p>
 */
final class Health {

	/** How long something may be heading towards its desired state before it is a problem. */
	static final long GRACE_SECONDS = 600;
	static final int MAX_PODS_DESCRIBED = 5;
	static final int MAX_WARNINGS = 50;

	static final String DEFAULT_CLASS_ANNOTATION = "storageclass.kubernetes.io/is-default-class";
	static final String SERVICE_NAME_LABEL = "kubernetes.io/service-name";
	static final String TEMPLATE_HASH_LABEL = "pod-template-hash";
	static final List<String> NODE_PRESSURES = List.of("MemoryPressure", "DiskPressure", "PIDPressure", "NetworkUnavailable");

	public static final String STUCK_TERMINATING = "stuck terminating for %s";
	public static final String PODS_STUCK = "pods stuck terminating";
	public static final String PODS_RESTARTED = "pods restarted in the last %s";
	public static final String RESTARTED = "container %s restarted %s ago after %s, %d restarts in all";
	public static final String PODS_CANNOT_RUN = "its pods cannot run";
	public static final String FAILED = "failed";
	public static final String VOLUME_LOST = "its volume is lost";
	public static final String WAITING_FOR_VOLUME = "waiting for a volume (%s)";
	public static final String NO_SUCH_CLASS = "waiting for a volume from storage class %s, which does not exist";
	public static final String NO_LB_ADDRESS = "its load balancer has no address yet";
	public static final String NO_ENDPOINTS = "no ready endpoints";
	public static final String NO_MATCHING_PODS = "no ready endpoints: no pod matches its selector %s";
	public static final String MATCHING_NOT_READY = "no ready endpoints: its %d pods matching %s are not ready";
	public static final String NODE_NOT_READY = "not ready";
	public static final String CORDONED = "cordoned";
	public static final String MORE_PODS = "and %d more";
	public static final String NOTE_NONE = "No problems found: checked %s.";
	public static final String NOTE_MORE_WARNINGS = " Showing the %d newest of %d Warning events.";
	public static final String NOTE_UNCHECKED = " Some objects could not be read, so they were not checked; see unchecked.";

	private static final ResourceType DEPLOYMENT = workload("Deployment", "deployments");
	private static final ResourceType STATEFUL_SET = workload("StatefulSet", "statefulsets");
	private static final ResourceType DAEMON_SET = workload("DaemonSet", "daemonsets");

	private static ResourceType workload(String kind, String plural) {
		return new ResourceType("apps", "v1", kind, plural, "", List.of(), true, false);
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
			if (!pods.isEmpty()) {
				AVector<ACell> v = Vectors.empty();
				for (String p : pods) v = v.conj(Strings.create(p));
				m = m.assoc(KubeFields.PODS, v);
			}
			return m;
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
	 * @param warnings     The newest Warning events within {@code since}, at most {@link #MAX_WARNINGS}
	 * @param warningTotal How many Warning events there were within {@code since}
	 * @param checked      How many objects of each sort were judged
	 */
	record Report(List<Finding> findings, List<Warning> warnings, int warningTotal, Map<AString, Long> checked) {

		List<Finding> at(Level level) {
			return findings.stream().filter(f -> f.level() == level).toList();
		}
	}

	private final Survey survey;
	private final long now;
	private final long cutoff;
	private final long sinceSeconds;

	private Health(Survey survey, long now, long sinceSeconds) {
		this.survey = survey;
		this.now = now;
		this.sinceSeconds = sinceSeconds;
		this.cutoff = sinceSeconds >= now / 1000 ? Long.MIN_VALUE : now - sinceSeconds * 1000;
	}

	/**
	 * Judges {@code survey} at {@code now} (milliseconds since the epoch), with
	 * restarts and Warning events counted from {@code sinceSeconds} before it.
	 */
	static Report judge(Survey survey, long now, long sinceSeconds) {
		return new Health(survey, now, sinceSeconds).report();
	}

	private Report report() {
		List<Finding> out = new ArrayList<>();
		Map<String, AMap<AString, ACell>> deployments = index(Survey.DEPLOYMENTS);
		Map<String, AMap<AString, ACell>> statefulSets = index(Survey.STATEFUL_SETS);
		Map<String, AMap<AString, ACell>> daemonSets = index(Survey.DAEMON_SETS);
		Map<String, AMap<AString, ACell>> jobs = index(Survey.JOBS);
		Map<String, String> replicaSetOwners = new HashMap<>();
		for (AMap<AString, ACell> rs : survey.of(Survey.REPLICA_SETS)) {
			ACell ref = controller(rs);
			if (ref != null && "Deployment".equals(Readiness.str(ref, "kind"))) replicaSetOwners.put(key(rs), Readiness.str(ref, "name"));
		}

		// Each pod under the workload it belongs to, so a broken workload is one finding with its pods
		Map<String, List<ACell>> podsOf = new HashMap<>();
		record Loose(ACell pod, String owner) {}
		List<Loose> loose = new ArrayList<>();
		for (AMap<AString, ACell> pod : survey.of(Survey.PODS)) {
			String ns = namespace(pod);
			ACell ref = controller(pod);
			if (ref == null) {
				loose.add(new Loose(pod, null));
				continue;
			}
			String kind = Readiness.str(ref, "kind");
			String name = Readiness.str(ref, "name");
			String owner = null;
			if ("ReplicaSet".equals(kind)) {
				String d = replicaSetOwners.get(ns + "/" + name);
				if (d == null) d = deploymentByTemplateHash(pod, name);
				if (d != null && deployments.containsKey(ns + "/" + d)) owner = "Deployment/" + ns + "/" + d;
			} else if (("StatefulSet".equals(kind) && statefulSets.containsKey(ns + "/" + name))
					|| ("DaemonSet".equals(kind) && daemonSets.containsKey(ns + "/" + name))
					|| ("Job".equals(kind) && jobs.containsKey(ns + "/" + name))) {
				owner = kind + "/" + ns + "/" + name;
			}
			if (owner != null) podsOf.computeIfAbsent(owner, k -> new ArrayList<>()).add(pod);
			else loose.add(new Loose(pod, kind + " " + name));
		}

		for (AMap<AString, ACell> d : deployments.values()) workload(out, DEPLOYMENT, d, podsOf.get("Deployment/" + key(d)));
		for (AMap<AString, ACell> s : statefulSets.values()) workload(out, STATEFUL_SET, s, podsOf.get("StatefulSet/" + key(s)));
		for (AMap<AString, ACell> d : daemonSets.values()) workload(out, DAEMON_SET, d, podsOf.get("DaemonSet/" + key(d)));
		for (AMap<AString, ACell> j : jobs.values()) job(out, j, podsOf.get("Job/" + key(j)));
		for (Loose l : loose) pod(out, l.pod(), l.owner());
		claims(out);
		services(out);
		nodes(out);

		out.sort(Comparator.comparing((Finding f) -> f.namespace() == null ? "" : f.namespace())
			.thenComparing(Finding::kind).thenComparing(Finding::name));
		List<Warning> warnings = warnings();
		Map<AString, Long> checked = new LinkedHashMap<>();
		checked.put(KubeFields.WORKLOADS, (long) (deployments.size() + statefulSets.size() + daemonSets.size()));
		checked.put(KubeFields.JOBS, (long) jobs.size());
		checked.put(KubeFields.PODS, (long) survey.of(Survey.PODS).size());
		checked.put(KubeFields.NODES, (long) survey.of(Survey.NODES).size());
		checked.put(KubeFields.CLAIMS, (long) survey.of(Survey.CLAIMS).size());
		checked.put(KubeFields.SERVICES, (long) survey.of(Survey.SERVICES).size());
		return new Report(out, warnings.subList(0, Math.min(MAX_WARNINGS, warnings.size())), warnings.size(), checked);
	}

	// ------------------------------------------------------------ workloads and pods

	/** A Deployment, StatefulSet or DaemonSet, judged with its pods. */
	private void workload(List<Finding> out, ResourceType type, AMap<AString, ACell> object, List<ACell> pods) {
		List<ACell> live = new ArrayList<>();
		List<ACell> replacing = new ArrayList<>();
		List<String> stuck = new ArrayList<>();
		if (pods != null) for (ACell pod : pods) {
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
				out.add(finding(Level.PROBLEM, type.kind(), object, null,
					PODS_RESTARTED.formatted(KubernetesAdapter.duration(sinceSeconds)), null, restarted));
			}
			return;
		}
		Long forSeconds = met ? null : waitingFor(type, object, live, replacing);
		Level level = verdict.state() == Readiness.State.FAILED || !outright.isEmpty() || !stuck.isEmpty()
			|| (forSeconds != null && forSeconds > GRACE_SECONDS) ? Level.PROBLEM : Level.IN_PROGRESS;
		List<String> described = new ArrayList<>(outright);
		described.addAll(notReady);
		described.addAll(stuck);
		described.addAll(restarted);
		out.add(finding(level, type.kind(), object, null, met ? PODS_STUCK : verdict.detail(), forSeconds, described));
	}

	/**
	 * How long a workload has been short of its desired state, counted from
	 * the first of these that is known: its longest-unready pod; a pod of it
	 * being replaced; a Deployment's last progress; the last change recorded
	 * on the object, by anyone, its controller's status updates included.
	 */
	private Long waitingFor(ResourceType type, ACell object, List<ACell> live, List<ACell> replacing) {
		Long since = null;
		for (ACell pod : live) {
			if (Readiness.podProblem(pod) == null) continue;
			Long t = unreadySince(pod);
			if (t != null && (since == null || t < since)) since = t;
		}
		for (ACell pod : since == null ? replacing : List.<ACell>of()) {
			Long deadline = millis(Readiness.str(pod, "metadata", "deletionTimestamp"));
			if (deadline == null) continue;
			long t = deadline - Readiness.num(pod, 0, "metadata", "deletionGracePeriodSeconds") * 1000;
			if (since == null || t < since) since = t;
		}
		if (since == null && type == DEPLOYMENT) {
			since = millis(Readiness.str(Readiness.conditionOf(object, "Progressing"), "lastUpdateTime"));
		}
		if (since == null) since = lastChange(object);
		return since == null ? null : Math.max(0, (now - since) / 1000);
	}

	/** The latest time any field manager changed the object, from its managedFields; null when none says. */
	private static Long lastChange(ACell object) {
		Long last = null;
		AVector<ACell> fields = RT.ensureVector(Readiness.at(object, "metadata", "managedFields"));
		if (fields != null) for (long i = 0; i < fields.count(); i++) {
			Long t = millis(Readiness.str(fields.get(i), "time"));
			if (t != null && (last == null || t > last)) last = t;
		}
		return last;
	}

	private void job(List<Finding> out, AMap<AString, ACell> job, List<ACell> pods) {
		String owner = ownerName(job);
		ACell failed = Readiness.conditionOf(job, "Failed");
		if ("True".equals(Readiness.str(failed, "status"))) {
			out.add(finding(Level.PROBLEM, "Job", job, owner, FAILED + Readiness.reasonOf(failed), null, List.of()));
			return;
		}
		if ("True".equals(Readiness.str(Readiness.conditionOf(job, "Complete"), "status")) || pods == null) return;
		List<String> outright = new ArrayList<>();
		for (ACell pod : pods) {
			if (terminating(pod) || finished(pod)) continue;
			String hard = Readiness.failingOutright(pod);
			if (hard != null) outright.add(describe(pod, hard));
		}
		if (!outright.isEmpty()) out.add(finding(Level.PROBLEM, "Job", job, owner, PODS_CANNOT_RUN, null, outright));
	}

	/** A pod not judged as part of a workload: its own, or one whose owner was not read. */
	private void pod(List<Finding> out, ACell pod, String owner) {
		if (terminating(pod)) {
			Long s = stuckFor(pod);
			if (s != null) out.add(finding(Level.PROBLEM, "Pod", pod, owner, STUCK_TERMINATING.formatted(Text.age(s)), s, List.of()));
			return;
		}
		String phase = Readiness.str(pod, "status", "phase");
		if ("Succeeded".equals(phase)) return;
		if ("Failed".equals(phase)) {
			String reason = Readiness.str(pod, "status", "reason");
			String message = Readiness.str(pod, "status", "message");
			String why = reason != null || message != null
				? (reason == null ? "" : reason) + (reason != null && message != null ? ": " : "") + (message == null ? "" : Readiness.clip(message))
				: Readiness.podProblem(pod);
			out.add(finding(Level.PROBLEM, "Pod", pod, owner, FAILED + (why == null ? "" : " (" + why + ")"), null, List.of()));
			return;
		}
		String hard = Readiness.failingOutright(pod);
		if (hard != null) {
			out.add(finding(Level.PROBLEM, "Pod", pod, owner, hard, ageOf(unreadySince(pod)), List.of()));
			return;
		}
		String problem = Readiness.podProblem(pod);
		if (problem == null) {
			String r = restarts(pod);
			if (r != null) out.add(finding(Level.PROBLEM, "Pod", pod, owner, r, null, List.of()));
			return;
		}
		Long forSeconds = ageOf(unreadySince(pod));
		out.add(finding(graced(forSeconds), "Pod", pod, owner, problem, forSeconds, List.of()));
	}

	/** {@code "container web restarted 4m ago after OOMKilled, 3 restarts in all"} for containers restarted within {@code since}; else null. */
	private String restarts(ACell pod) {
		AVector<ACell> statuses = RT.ensureVector(RT.getIn(pod, KubeFields.STATUS, KubeFields.CONTAINER_STATUSES));
		if (statuses == null) return null;
		List<String> parts = new ArrayList<>();
		for (long i = 0; i < statuses.count(); i++) {
			ACell s = statuses.get(i);
			Long finished = millis(Readiness.str(s, "lastState", "terminated", "finishedAt"));
			if (finished == null || finished < cutoff) continue;
			String reason = Readiness.str(s, "lastState", "terminated", "reason");
			long code = Readiness.num(s, -1, "lastState", "terminated", "exitCode");
			String how = (reason == null ? "exit" : reason) + (code < 0 || "Completed".equals(reason) ? "" : " (exit code " + code + ")");
			parts.add(RESTARTED.formatted(Readiness.str(s, "name"), Text.age(Math.max(0, (now - finished) / 1000)), how,
				Readiness.num(s, 0, "restartCount")));
		}
		return parts.isEmpty() ? null : String.join("; ", parts);
	}

	// ------------------------------------------------------------ claims, services, nodes

	private void claims(List<Finding> out) {
		Map<String, AMap<AString, ACell>> classes = new HashMap<>();
		String defaultClass = null;
		for (AMap<AString, ACell> c : survey.of(Survey.STORAGE_CLASSES)) {
			String name = Readiness.str(c, "metadata", "name");
			classes.put(name, c);
			if ("true".equals(Readiness.str(c, "metadata", "annotations", DEFAULT_CLASS_ANNOTATION))) defaultClass = name;
		}
		boolean classesKnown = survey.covers(Survey.STORAGE_CLASSES, null);
		for (AMap<AString, ACell> claim : survey.of(Survey.CLAIMS)) {
			String phase = Readiness.str(claim, "status", "phase");
			if ("Lost".equals(phase)) {
				out.add(finding(Level.PROBLEM, "PersistentVolumeClaim", claim, null, VOLUME_LOST, null, List.of()));
				continue;
			}
			if (phase != null && !"Pending".equals(phase)) continue;
			// A claim whose class binds on first use waits for a pod, and a pod waiting on it is reported itself
			ACell named = Readiness.at(claim, "spec", "storageClassName");
			String problem;
			if (named instanceof AString s && s.isEmpty()) {
				problem = WAITING_FOR_VOLUME.formatted("no storage class");
			} else {
				String className = named instanceof AString s ? s.toString() : defaultClass;
				if (className == null || !classesKnown) continue;
				AMap<AString, ACell> cls = classes.get(className);
				if (cls == null) {
					problem = NO_SUCH_CLASS.formatted(className);
				} else if ("WaitForFirstConsumer".equals(Readiness.str(cls, "volumeBindingMode"))) {
					continue;
				} else {
					problem = WAITING_FOR_VOLUME.formatted("storage class " + className);
				}
			}
			Long forSeconds = ageOf(created(claim));
			out.add(finding(graced(forSeconds), "PersistentVolumeClaim", claim, null, problem, forSeconds, List.of()));
		}
	}

	private void services(List<Finding> out) {
		Map<String, Integer> ready = new HashMap<>();
		for (AMap<AString, ACell> slice : survey.of(Survey.ENDPOINT_SLICES)) {
			String service = Readiness.str(slice, "metadata", "labels", SERVICE_NAME_LABEL);
			if (service == null) continue;
			int n = 0;
			AVector<ACell> endpoints = RT.ensureVector(RT.getIn(slice, KubeFields.ENDPOINTS));
			if (endpoints != null) for (long i = 0; i < endpoints.count(); i++) {
				// An endpoint's ready condition is true unless it says false
				if (!(Readiness.at(endpoints.get(i), "conditions", "ready") instanceof CVMBool b) || b.booleanValue()) n++;
			}
			ready.merge(namespace(slice) + "/" + service, n, Integer::sum);
		}
		for (AMap<AString, ACell> svc : survey.of(Survey.SERVICES)) {
			String ns = namespace(svc);
			String type = Readiness.str(svc, "spec", "type");
			if ("ExternalName".equals(type)) continue;
			List<String> issues = new ArrayList<>();
			Level level = Level.IN_PROGRESS;
			Long forSeconds = null;
			if ("LoadBalancer".equals(type)) {
				AVector<ACell> ingress = RT.ensureVector(Readiness.at(svc, "status", "loadBalancer", "ingress"));
				if (ingress == null || ingress.count() == 0) {
					forSeconds = ageOf(created(svc));
					level = graced(forSeconds);
					issues.add(NO_LB_ADDRESS);
				}
			}
			AMap<AString, ACell> selector = RT.castMap(Readiness.at(svc, "spec", "selector"));
			if (selector != null && selector.count() > 0 && survey.covers(Survey.ENDPOINT_SLICES, ns)
					&& ready.getOrDefault(ns + "/" + Readiness.str(svc, "metadata", "name"), 0) == 0) {
				String selectorText = selectorText(selector);
				if (!survey.covers(Survey.PODS, ns)) {
					issues.add(NO_ENDPOINTS);
					level = Level.PROBLEM;
				} else {
					List<ACell> matching = new ArrayList<>();
					for (AMap<AString, ACell> pod : survey.of(Survey.PODS)) {
						if (ns.equals(namespace(pod)) && !terminating(pod) && !finished(pod) && matches(pod, selector)) matching.add(pod);
					}
					if (matching.isEmpty()) {
						issues.add(NO_MATCHING_PODS.formatted(selectorText));
						level = Level.PROBLEM;
					} else {
						Long since = null;
						for (ACell pod : matching) {
							Long t = unreadySince(pod);
							if (t != null && (since == null || t < since)) since = t;
						}
						Long unready = ageOf(since);
						if (unready != null && (forSeconds == null || unready > forSeconds)) forSeconds = unready;
						if (graced(unready) == Level.PROBLEM) level = Level.PROBLEM;
						issues.add(MATCHING_NOT_READY.formatted(matching.size(), selectorText));
					}
				}
			}
			if (!issues.isEmpty()) out.add(finding(level, "Service", svc, null, String.join("; ", issues), forSeconds, List.of()));
		}
	}

	private void nodes(List<Finding> out) {
		for (AMap<AString, ACell> node : survey.of(Survey.NODES)) {
			List<String> issues = new ArrayList<>();
			Long forSeconds = null;
			ACell ready = Readiness.conditionOf(node, "Ready");
			if (!"True".equals(Readiness.str(ready, "status"))) {
				issues.add(NODE_NOT_READY + (ready == null ? "" : Readiness.reasonOf(ready)));
				forSeconds = ageOf(millis(Readiness.str(ready, "lastTransitionTime")));
			}
			for (String pressure : NODE_PRESSURES) {
				ACell c = Readiness.conditionOf(node, pressure);
				if ("True".equals(Readiness.str(c, "status"))) issues.add(pressure + Readiness.reasonOf(c));
			}
			if (Readiness.at(node, "spec", "unschedulable") instanceof CVMBool b && b.booleanValue()) issues.add(CORDONED);
			if (!issues.isEmpty()) out.add(finding(Level.PROBLEM, "Node", node, null, String.join("; ", issues), forSeconds, List.of()));
		}
	}

	// ------------------------------------------------------------ warnings

	private List<Warning> warnings() {
		List<Warning> found = new ArrayList<>();
		for (AMap<AString, ACell> e : survey.of(Survey.EVENTS)) {
			if (!"Warning".equals(Readiness.str(e, "type"))) continue;
			// Events written through events.k8s.io carry eventTime and series instead of lastTimestamp
			String last = firstOf(Readiness.str(e, "series", "lastObservedTime"), Readiness.str(e, "lastTimestamp"),
				Readiness.str(e, "eventTime"), Readiness.str(e, "metadata", "creationTimestamp"));
			Long at = millis(last);
			if (at == null || at < cutoff) continue;
			String ns = Readiness.str(e, "involvedObject", "namespace");
			String object = Readiness.str(e, "involvedObject", "kind") + " " + (ns == null ? "" : ns + "/")
				+ Readiness.str(e, "involvedObject", "name");
			long count = Math.max(1, Math.max(Readiness.num(e, 0, "series", "count"), Readiness.num(e, 0, "count")));
			String message = Readiness.str(e, "message");
			found.add(new Warning(object, Readiness.str(e, "reason"), message == null ? null : Readiness.clip(message),
				count, last, at));
		}
		found.sort(Comparator.comparingLong(Warning::at).reversed().thenComparing(Warning::object));
		return found;
	}

	// ------------------------------------------------------------ helpers

	private Finding finding(Level level, String kind, ACell object, String owner, String problem, Long forSeconds, List<String> pods) {
		List<String> shown = pods;
		if (pods.size() > MAX_PODS_DESCRIBED) {
			shown = new ArrayList<>(pods.subList(0, MAX_PODS_DESCRIBED));
			shown.add(MORE_PODS.formatted(pods.size() - MAX_PODS_DESCRIBED));
		}
		return new Finding(level, kind, namespace(object), Readiness.str(object, "metadata", "name"), owner, problem,
			forSeconds, List.copyOf(shown));
	}

	private static Level graced(Long forSeconds) {
		return forSeconds != null && forSeconds > GRACE_SECONDS ? Level.PROBLEM : Level.IN_PROGRESS;
	}

	private Long ageOf(Long since) {
		return since == null ? null : Math.max(0, (now - since) / 1000);
	}

	private static String describe(ACell pod, String why) {
		return Readiness.str(pod, "metadata", "name") + " (" + why + ")";
	}

	private Map<String, AMap<AString, ACell>> index(Survey.Part part) {
		Map<String, AMap<AString, ACell>> m = new LinkedHashMap<>();
		for (AMap<AString, ACell> o : survey.of(part)) m.put(key(o), o);
		return m;
	}

	private static String key(ACell object) {
		return namespace(object) + "/" + Readiness.str(object, "metadata", "name");
	}

	private static String namespace(ACell object) {
		return Readiness.str(object, "metadata", "namespace");
	}

	/** The owner reference marked as the object's controller, or null. */
	static ACell controller(ACell object) {
		AVector<ACell> refs = RT.ensureVector(Readiness.at(object, "metadata", "ownerReferences"));
		if (refs != null) for (long i = 0; i < refs.count(); i++) {
			if (Readiness.at(refs.get(i), "controller") instanceof CVMBool b && b.booleanValue()) return refs.get(i);
		}
		return null;
	}

	/** {@code "CronJob nightly"} for an object with a controller, else null. */
	private static String ownerName(ACell object) {
		ACell ref = controller(object);
		return ref == null ? null : Readiness.str(ref, "kind") + " " + Readiness.str(ref, "name");
	}

	/**
	 * The Deployment a ReplicaSet's pod belongs to by naming alone, when the
	 * ReplicaSets were not read: a Deployment names each of its ReplicaSets
	 * after itself and the pod template's hash, which its pods carry as a label.
	 */
	private static String deploymentByTemplateHash(ACell pod, String replicaSet) {
		String hash = Readiness.str(pod, "metadata", "labels", TEMPLATE_HASH_LABEL);
		if (hash == null || !replicaSet.endsWith("-" + hash)) return null;
		return replicaSet.substring(0, replicaSet.length() - hash.length() - 1);
	}

	private static boolean terminating(ACell pod) {
		return Readiness.str(pod, "metadata", "deletionTimestamp") != null;
	}

	private static boolean finished(ACell pod) {
		String phase = Readiness.str(pod, "status", "phase");
		return "Succeeded".equals(phase) || "Failed".equals(phase);
	}

	/** How long a terminating pod has outlived its grace period, once that exceeds {@link #GRACE_SECONDS}; else null. */
	private Long stuckFor(ACell pod) {
		Long deadline = millis(Readiness.str(pod, "metadata", "deletionTimestamp"));
		if (deadline == null) return null;
		long over = (now - deadline) / 1000;
		return over > GRACE_SECONDS ? over : null;
	}

	/** When a pod stopped being ready, or was created when it never was. */
	private static Long unreadySince(ACell pod) {
		ACell ready = Readiness.conditionOf(pod, "Ready");
		if (ready != null && !"True".equals(Readiness.str(ready, "status"))) {
			Long t = millis(Readiness.str(ready, "lastTransitionTime"));
			if (t != null) return t;
		}
		return created(pod);
	}

	private static Long created(ACell object) {
		return millis(Readiness.str(object, "metadata", "creationTimestamp"));
	}

	private static boolean matches(ACell pod, AMap<AString, ACell> selector) {
		for (long i = 0; i < selector.count(); i++) {
			var e = selector.entryAt(i);
			ACell label = Readiness.at(pod, "metadata", "labels", String.valueOf(e.getKey()));
			if (label == null || !label.equals(e.getValue())) return false;
		}
		return true;
	}

	private static String selectorText(AMap<AString, ACell> selector) {
		List<String> terms = new ArrayList<>();
		for (long i = 0; i < selector.count(); i++) terms.add(selector.entryAt(i).getKey() + "=" + selector.entryAt(i).getValue());
		terms.sort(null);
		return String.join(",", terms);
	}

	private static String firstOf(String... values) {
		for (String v : values) if (v != null) return v;
		return null;
	}

	/** An RFC 3339 time as Kubernetes writes it, to milliseconds since the epoch; null when absent or unreadable. */
	static Long millis(String time) {
		if (time == null) return null;
		try {
			return Instant.parse(time).toEpochMilli();
		} catch (DateTimeParseException e) {
			return null;
		}
	}
}
