package covia.adapter.kubernetes;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.exception.InvalidInputException;

/**
 * Whether an object has reached what {@code kubernetes:wait} waits for, judged
 * from the object alone as {@code kubectl rollout status} and
 * {@code kubectl wait} judge it, with a short account of where it stands.
 *
 * <p>Ready means: a Deployment, StatefulSet or DaemonSet whose rollout is
 * complete; a ReplicaSet with all its replicas ready; a Pod whose Ready
 * condition is True; a Job that is complete; a PersistentVolumeClaim that is
 * bound; a Service that has an address (at once for any but a
 * LoadBalancer); and for any other kind, a Ready condition that is True.</p>
 */
final class Readiness {
	private Readiness() {}

	public static final String BAD_FOR = "for must be ready, deleted, or condition=<Type> (or condition=<Type>=<Status>, default True)";

	/** Where an object stands against a goal. */
	enum State { MET, WAITING, FAILED }

	/** Where an object stands, and in a few words why. */
	record Verdict(State state, String detail) {
		static Verdict met(String detail) {
			return new Verdict(State.MET, detail);
		}

		static Verdict waiting(String detail) {
			return new Verdict(State.WAITING, detail);
		}

		static Verdict failed(String detail) {
			return new Verdict(State.FAILED, detail);
		}
	}

	enum Kind { READY, DELETED, CONDITION }

	/** What to wait for: ready, deleted, or a condition with a status. */
	record Goal(Kind kind, String type, String status) {

		static final Goal READY = new Goal(Kind.READY, null, null);
		static final Goal DELETED = new Goal(Kind.DELETED, null, null);

		/** {@code for} as a caller writes it; ready when absent. */
		static Goal parse(String text) {
			if (text == null) return READY;
			String t = text.trim();
			if (t.equalsIgnoreCase("ready")) return READY;
			if (t.equalsIgnoreCase("deleted") || t.equalsIgnoreCase("delete")) return DELETED;
			if (t.regionMatches(true, 0, "condition=", 0, 10)) {
				String[] parts = t.substring(10).split("=", -1);
				if (parts.length <= 2 && !parts[0].isBlank() && (parts.length == 1 || !parts[1].isBlank())) {
					return new Goal(Kind.CONDITION, parts[0].trim(), parts.length == 2 ? parts[1].trim() : "True");
				}
			}
			throw new InvalidInputException(BAD_FOR);
		}

		/** The goal as it reads after "to be": {@code ready}, {@code deleted}, {@code Available=True}. */
		String describe() {
			return switch (kind) {
				case READY -> "ready";
				case DELETED -> "deleted";
				case CONDITION -> type + "=" + status;
			};
		}
	}

	/** Where {@code object} of {@code type} stands against {@code goal}; a null object is one that is not there. */
	static Verdict judge(Goal goal, ResourceType type, ACell object) {
		if (goal.kind() == Kind.DELETED) return deleted(object);
		if (object == null) return Verdict.failed("it was deleted");
		if (goal.kind() == Kind.CONDITION) return condition(object, goal.type(), goal.status());
		String group = type.group();
		if (group.equals("apps")) {
			switch (type.kind()) {
				case "Deployment": return deployment(object);
				case "StatefulSet": return statefulSet(object);
				case "DaemonSet": return daemonSet(object);
				case "ReplicaSet": return replicaSet(object);
				default: break;
			}
		} else if (group.isEmpty()) {
			switch (type.kind()) {
				case "Pod": return pod(object);
				case "PersistentVolumeClaim": return claim(object);
				case "Service": return service(object);
				default: break;
			}
		} else if (group.equals("batch") && type.kind().equals("Job")) {
			return job(object);
		}
		return condition(object, "Ready", "True");
	}

	private static Verdict deleted(ACell object) {
		if (object == null) return Verdict.met("it is gone");
		if (str(object, "metadata", "deletionTimestamp") == null) return Verdict.waiting("it still exists");
		List<String> finalizers = strings(RT.getIn(object, KubeFields.METADATA, FINALIZERS));
		return Verdict.waiting(finalizers.isEmpty() ? "it is being deleted"
			: "it is being deleted, waiting on finalizers " + String.join(", ", finalizers));
	}

	/** Whether the controller has acted on the latest change to the object's spec. */
	private static boolean seen(ACell object) {
		return num(object, 0, "status", "observedGeneration") >= num(object, 0, "metadata", "generation");
	}

	private static final String NOT_SEEN = "its controller has not yet acted on the latest change";

	private static Verdict deployment(ACell d) {
		if (!seen(d)) return Verdict.waiting(NOT_SEEN);
		ACell progressing = conditionOf(d, "Progressing");
		if ("ProgressDeadlineExceeded".equals(str(progressing, "reason"))) {
			String message = str(progressing, "message");
			return Verdict.failed("its rollout passed its progress deadline" + (message == null ? "" : " (" + message + ")"));
		}
		long replicas = num(d, 1, "spec", "replicas");
		long updated = num(d, 0, "status", "updatedReplicas");
		long total = num(d, 0, "status", "replicas");
		long available = num(d, 0, "status", "availableReplicas");
		if (updated < replicas) return Verdict.waiting(updated + " of " + replicas + " replicas updated");
		if (total > updated) return Verdict.waiting((total - updated) + " old replicas still terminating");
		if (available < updated) return Verdict.waiting(available + " of " + updated + " updated replicas available");
		return Verdict.met(replicas == 0 ? "scaled to 0" : replicas + " of " + replicas + " replicas updated and available");
	}

	private static Verdict statefulSet(ACell s) {
		if (!seen(s)) return Verdict.waiting(NOT_SEEN);
		long replicas = num(s, 1, "spec", "replicas");
		long ready = num(s, 0, "status", "readyReplicas");
		if (ready < replicas) return Verdict.waiting(ready + " of " + replicas + " replicas ready");
		String strategy = str(s, "spec", "updateStrategy", "type");
		if (strategy == null || strategy.equals("RollingUpdate")) {
			long updated = num(s, 0, "status", "updatedReplicas");
			long partition = num(s, 0, "spec", "updateStrategy", "rollingUpdate", "partition");
			if (partition > 0) {
				if (updated < replicas - partition) {
					return Verdict.waiting(updated + " of " + (replicas - partition) + " replicas updated (partition " + partition + ")");
				}
			} else {
				String update = str(s, "status", "updateRevision");
				String current = str(s, "status", "currentRevision");
				if (update != null && !update.equals(current)) {
					return Verdict.waiting(updated + " of " + replicas + " replicas updated to the new revision");
				}
			}
		}
		return Verdict.met(replicas + " of " + replicas + " replicas ready");
	}

	private static Verdict daemonSet(ACell d) {
		if (!seen(d)) return Verdict.waiting(NOT_SEEN);
		long desired = num(d, 0, "status", "desiredNumberScheduled");
		long updated = num(d, 0, "status", "updatedNumberScheduled");
		long available = num(d, 0, "status", "numberAvailable");
		if (updated < desired) return Verdict.waiting(updated + " of " + desired + " pods updated");
		if (available < desired) return Verdict.waiting(available + " of " + desired + " pods available");
		return Verdict.met(desired + " of " + desired + " pods updated and available");
	}

	private static Verdict replicaSet(ACell r) {
		if (!seen(r)) return Verdict.waiting(NOT_SEEN);
		long replicas = num(r, 1, "spec", "replicas");
		long ready = num(r, 0, "status", "readyReplicas");
		if (ready < replicas) return Verdict.waiting(ready + " of " + replicas + " replicas ready");
		return Verdict.met(replicas + " of " + replicas + " replicas ready");
	}

	private static Verdict pod(ACell p) {
		String phase = str(p, "status", "phase");
		if ("Failed".equals(phase)) {
			String problem = podProblem(p);
			return Verdict.failed("it failed" + (problem == null ? "" : " (" + problem + ")"));
		}
		if ("Succeeded".equals(phase)) return Verdict.failed("it has run to completion, so it will not become ready");
		if ("True".equals(str(conditionOf(p, "Ready"), "status"))) return Verdict.met("running and ready");
		String problem = podProblem(p);
		return Verdict.waiting(problem != null ? problem : "phase " + (phase == null ? "unknown" : phase));
	}

	private static Verdict job(ACell j) {
		ACell failed = conditionOf(j, "Failed");
		if ("True".equals(str(failed, "status"))) {
			return Verdict.failed("it failed" + reasonOf(failed));
		}
		if ("True".equals(str(conditionOf(j, "Complete"), "status"))) return Verdict.met("complete");
		return Verdict.waiting(num(j, 0, "status", "active") + " active, " + num(j, 0, "status", "succeeded")
			+ " succeeded, " + num(j, 0, "status", "failed") + " failed");
	}

	private static Verdict claim(ACell c) {
		String phase = str(c, "status", "phase");
		if ("Bound".equals(phase)) return Verdict.met("bound");
		if ("Lost".equals(phase)) return Verdict.failed("its volume is lost");
		return Verdict.waiting("phase " + (phase == null ? "Pending" : phase));
	}

	private static Verdict service(ACell s) {
		if (!"LoadBalancer".equals(str(s, "spec", "type"))) return Verdict.met("it has its cluster address");
		AVector<ACell> ingress = RT.ensureVector(RT.getIn(s, KubeFields.STATUS, LOAD_BALANCER, INGRESS));
		if (ingress != null && ingress.count() > 0) {
			ACell first = ingress.get(0);
			String address = str(first, "ip") != null ? str(first, "ip") : str(first, "hostname");
			return Verdict.met("its load balancer has address " + address);
		}
		return Verdict.waiting("its load balancer has no address yet");
	}

	private static Verdict condition(ACell object, String type, String status) {
		ACell c = conditionOf(object, type);
		if (c == null) return Verdict.waiting("it has no " + type + " condition yet");
		String actual = str(c, "status");
		String named = str(c, "type");
		if (status.equalsIgnoreCase(String.valueOf(actual))) return Verdict.met("condition " + named + " is " + actual);
		return Verdict.waiting("condition " + named + " is " + actual + reasonOf(c));
	}

	/**
	 * Why a pod is not running and ready, in a few words, or null when it is:
	 * a container waiting (with how its last run ended), a container running
	 * but not ready, a pod the scheduler cannot place, or its phase.
	 */
	static String podProblem(ACell pod) {
		String phase = str(pod, "status", "phase");
		ACell scheduled = conditionOf(pod, "PodScheduled");
		if ("False".equals(str(scheduled, "status"))) {
			return "not scheduled" + reasonOf(scheduled);
		}
		// Init containers run first, so one that has not finished explains the rest
		AVector<ACell> init = RT.ensureVector(RT.getIn(pod, KubeFields.STATUS, INIT_CONTAINER_STATUSES));
		if (init != null) for (long i = 0; i < init.count(); i++) {
			ACell s = init.get(i);
			String problem = containerProblem("init container ", s);
			if (problem != null) return problem;
			if (RT.getIn(s, STATE, RUNNING) != null) return "init container " + str(s, "name") + " still running";
		}
		AVector<ACell> main = RT.ensureVector(RT.getIn(pod, KubeFields.STATUS, KubeFields.CONTAINER_STATUSES));
		boolean allReady = main != null && main.count() > 0;
		if (main != null) for (long i = 0; i < main.count(); i++) {
			ACell s = main.get(i);
			String problem = containerProblem("container ", s);
			if (problem != null) return problem;
			if (!(RT.getIn(s, KubeFields.READY) instanceof CVMBool b) || !b.booleanValue()) {
				allReady = false;
				if (RT.getIn(s, STATE, RUNNING) != null) {
					return "container " + str(s, "name") + " running but not ready" + lastRun(s, num(s, 0, "restartCount"));
				}
			}
		}
		if ("Running".equals(phase) && allReady) return null;
		return "phase " + (phase == null ? "unknown" : phase);
	}

	/**
	 * Container waiting reasons that do not clear by themselves: a crash loop,
	 * an image that cannot be pulled, or a container that cannot be created.
	 */
	static final Set<String> STUCK_WAITING = Set.of("CrashLoopBackOff", "ImagePullBackOff", "ErrImagePull",
		"ErrImageNeverPull", "InvalidImageName", "CreateContainerConfigError", "CreateContainerError", "RunContainerError");

	/**
	 * Why a pod is failing outright, as {@link #podProblem} says it, or null
	 * when it is not: a container, init containers included, waiting for a
	 * reason that does not clear by itself. A pod still being scheduled or
	 * started is not failing outright, however long it takes.
	 */
	static String failingOutright(ACell pod) {
		for (AString field : List.of(INIT_CONTAINER_STATUSES, KubeFields.CONTAINER_STATUSES)) {
			AVector<ACell> statuses = RT.ensureVector(RT.getIn(pod, KubeFields.STATUS, field));
			if (statuses != null) for (long i = 0; i < statuses.count(); i++) {
				String waiting = str(statuses.get(i), "state", "waiting", "reason");
				if (waiting != null && STUCK_WAITING.contains(waiting)) return podProblem(pod);
			}
		}
		return null;
	}

	/** A container that is waiting, or ended other than by completing, in a few words; else null. */
	private static String containerProblem(String what, ACell s) {
		String container = str(s, "name");
		long restarts = num(s, 0, "restartCount");
		String waiting = str(s, "state", "waiting", "reason");
		if (waiting != null) {
			return what + container + " " + waiting + quoted(str(s, "state", "waiting", "message")) + lastRun(s, restarts);
		}
		String terminated = str(s, "state", "terminated", "reason");
		if (terminated != null && !"Completed".equals(terminated)) {
			return what + container + " terminated: " + terminated
				+ exitCode(num(s, -1, "state", "terminated", "exitCode")) + lastRun(s, restarts);
		}
		return null;
	}

	/** {@code ", last run OOMKilled, restarted 4 times"}, or as much of it as applies. */
	private static String lastRun(ACell status, long restarts) {
		String last = str(status, "lastState", "terminated", "reason");
		StringBuilder sb = new StringBuilder();
		if (last != null) sb.append(", last run ").append(last);
		if (restarts > 0) sb.append(", restarted ").append(restarts).append(restarts == 1 ? " time" : " times");
		return sb.toString();
	}

	private static String exitCode(long code) {
		return code < 0 ? "" : " (exit code " + code + ")";
	}

	/** {@code " (Reason: message)"} from a condition, or as much of it as it has. */
	static String reasonOf(ACell condition) {
		String reason = str(condition, "reason");
		String message = str(condition, "message");
		if (reason == null && message == null) return "";
		if (message == null) return " (" + reason + ")";
		return " (" + (reason == null ? "" : reason + ": ") + clip(message) + ")";
	}

	private static String quoted(String message) {
		return message == null ? "" : ": " + clip(message);
	}

	static final int MAX_MESSAGE = 200;

	static String clip(String message) {
		String m = message.strip();
		return m.length() > MAX_MESSAGE ? m.substring(0, MAX_MESSAGE) + "…" : m;
	}

	/** The condition of {@code type} in an object's {@code status.conditions}, matched without regard to case. */
	static ACell conditionOf(ACell object, String type) {
		AVector<ACell> conditions = RT.ensureVector(RT.getIn(object, KubeFields.STATUS, CONDITIONS));
		if (conditions == null) return null;
		for (long i = 0; i < conditions.count(); i++) {
			String t = str(conditions.get(i), "type");
			if (t != null && t.toLowerCase(Locale.ROOT).equals(type.toLowerCase(Locale.ROOT))) return conditions.get(i);
		}
		return null;
	}

	private static final AString CONDITIONS = Strings.intern("conditions");
	private static final AString FINALIZERS = Strings.intern("finalizers");
	private static final AString INIT_CONTAINER_STATUSES = Strings.intern("initContainerStatuses");
	private static final AString LOAD_BALANCER = Strings.intern("loadBalancer");
	private static final AString INGRESS = Strings.intern("ingress");
	private static final AString STATE = Strings.intern("state");
	private static final AString RUNNING = Strings.intern("running");

	static ACell at(ACell cell, String... path) {
		ACell v = cell;
		for (String p : path) {
			if (v == null) return null;
			v = RT.getIn(v, Strings.create(p));
		}
		return v;
	}

	static String str(ACell cell, String... path) {
		return Manifests.str(at(cell, path));
	}

	static long num(ACell cell, long absent, String... path) {
		ACell v = at(cell, path);
		return v instanceof CVMLong n ? n.longValue() : absent;
	}

	private static List<String> strings(ACell cell) {
		List<String> out = new ArrayList<>();
		AVector<ACell> v = RT.ensureVector(cell);
		if (v != null) for (long i = 0; i < v.count(); i++) {
			String s = Manifests.str(v.get(i));
			if (s != null) out.add(s);
		}
		return out;
	}
}
