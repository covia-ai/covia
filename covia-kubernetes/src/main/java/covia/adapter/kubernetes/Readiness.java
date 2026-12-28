package covia.adapter.kubernetes;

import static covia.adapter.kubernetes.KubeObject.conditionOf;
import static covia.adapter.kubernetes.KubeObject.isSo;
import static covia.adapter.kubernetes.KubeObject.isTrue;
import static covia.adapter.kubernetes.KubeObject.list;
import static covia.adapter.kubernetes.KubeObject.num;
import static covia.adapter.kubernetes.KubeObject.str;
import static covia.adapter.kubernetes.KubeObject.strings;

import java.util.List;
import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AVector;
import covia.exception.InvalidInputException;

/**
 * Whether an object has reached what {@code kubernetes:wait} waits for, judged
 * from the object alone as {@code kubectl rollout status} and
 * {@code kubectl wait} judge it, with a short account of where it stands.
 *
 * <p>Ready means: a Deployment, StatefulSet or DaemonSet whose rollout is
 * complete, where its update strategy rolls its pods out by itself; a
 * ReplicaSet with all its replicas ready; a Pod whose Ready condition is True;
 * a Job that is complete; a PersistentVolumeClaim that is bound; a Service
 * that has an address (at once for any but a LoadBalancer); and for any other
 * kind, a Ready condition that is True.</p>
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
		List<String> finalizers = strings(object, "metadata", "finalizers");
		return Verdict.waiting(finalizers.isEmpty() ? "it is being deleted"
			: "it is being deleted, waiting on finalizers " + String.join(", ", finalizers));
	}

	/** Whether the controller has acted on the latest change to the object's spec. */
	private static boolean seen(ACell object) {
		return num(object, 0, "status", "observedGeneration") >= num(object, 0, "metadata", "generation");
	}

	/** Whether a StatefulSet or DaemonSet updates its pods by itself, rather than only as someone deletes them. */
	private static boolean rollsOut(ACell object) {
		return !"OnDelete".equals(str(object, "spec", "updateStrategy", "type"));
	}

	private static final String NOT_SEEN = "its controller has not yet acted on the latest change";
	public static final String PAUSED = "; its rollout is paused (spec.paused)";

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
		String paused = isTrue(d, "spec", "paused") ? PAUSED : "";
		if (updated < replicas) return Verdict.waiting(updated + " of " + replicas + " replicas updated" + paused);
		if (total > updated) return Verdict.waiting((total - updated) + " old replicas still terminating" + paused);
		if (available < updated) return Verdict.waiting(available + " of " + updated + " updated replicas available");
		return Verdict.met(replicas == 0 ? "scaled to 0" : replicas + " of " + replicas + " replicas updated and available");
	}

	private static Verdict statefulSet(ACell s) {
		if (!seen(s)) return Verdict.waiting(NOT_SEEN);
		long replicas = num(s, 1, "spec", "replicas");
		long ready = num(s, 0, "status", "readyReplicas");
		if (ready < replicas) return Verdict.waiting(ready + " of " + replicas + " replicas ready");
		if (rollsOut(s)) {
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
		if (updated < desired && rollsOut(d)) return Verdict.waiting(updated + " of " + desired + " pods updated");
		if (available < desired) return Verdict.waiting(available + " of " + desired + " pods available");
		return Verdict.met(desired + " of " + desired + " pods available");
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
		if ("Failed".equals(phase)) return Verdict.failed("it failed (" + podProblem(p) + ")");
		if ("Succeeded".equals(phase)) return Verdict.failed("it has run to completion, so it will not become ready");
		if (isSo(p, "Ready")) return Verdict.met("running and ready");
		String problem = podProblem(p);
		return Verdict.waiting(problem != null ? problem : "phase " + (phase == null ? "unknown" : phase));
	}

	private static Verdict job(ACell j) {
		if (isSo(j, "Failed")) return Verdict.failed("it failed" + reasonOf(conditionOf(j, "Failed")));
		if (isSo(j, "Complete")) return Verdict.met("complete");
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
		AVector<ACell> ingress = list(s, "status", "loadBalancer", "ingress");
		if (ingress.isEmpty()) return Verdict.waiting("its load balancer has no address yet");
		ACell first = ingress.get(0);
		return Verdict.met("its load balancer has address " + (str(first, "ip") != null ? str(first, "ip") : str(first, "hostname")));
	}

	private static Verdict condition(ACell object, String type, String status) {
		ACell c = conditionOf(object, type);
		if (c == null) return Verdict.waiting("it has no " + type + " condition yet");
		String actual = str(c, "status");
		String named = str(c, "type");
		if (status.equalsIgnoreCase(actual)) return Verdict.met("condition " + named + " is " + actual);
		return Verdict.waiting("condition " + named + " is " + actual + reasonOf(c));
	}

	/**
	 * Why a pod is not running and ready, in a few words, or null when it is:
	 * a pod the scheduler cannot place, a container waiting (with how its last
	 * run ended), a container running but not ready, its phase, or a Ready
	 * condition that is False though its containers are ready, as a readiness
	 * gate or a node that stopped answering makes it.
	 */
	static String podProblem(ACell pod) {
		ACell scheduled = conditionOf(pod, "PodScheduled");
		if ("False".equals(str(scheduled, "status"))) return "not scheduled" + reasonOf(scheduled);
		// Init containers run first, so one that has not finished explains the rest
		for (ACell s : list(pod, "status", "initContainerStatuses")) {
			String problem = containerProblem(pod, true, s);
			if (problem != null) return problem;
			if (KubeObject.at(s, "state", "running") != null && !isTrue(s, "ready")) {
				return "init container " + str(s, "name") + " still running";
			}
		}
		AVector<ACell> main = list(pod, "status", "containerStatuses");
		boolean allReady = !main.isEmpty();
		for (ACell s : main) {
			String problem = containerProblem(pod, false, s);
			if (problem != null) return problem;
			if (isTrue(s, "ready")) continue;
			allReady = false;
			if (KubeObject.at(s, "state", "running") != null) {
				return "container " + str(s, "name") + " running but not ready" + lastRun(s, num(s, 0, "restartCount"));
			}
		}
		String phase = str(pod, "status", "phase");
		if (!"Running".equals(phase) || !allReady) return "phase " + (phase == null ? "unknown" : phase);
		ACell ready = conditionOf(pod, "Ready");
		return "False".equals(str(ready, "status")) ? "not ready though its containers are" + reasonOf(ready) : null;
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
	 * reason that does not clear by itself, or ended and waiting to be
	 * restarted again. A pod still being scheduled or
	 * started is not failing outright, however long it takes.
	 */
	static String failingOutright(ACell pod) {
		for (boolean init : new boolean[] { true, false }) {
			for (ACell s : list(pod, "status", init ? "initContainerStatuses" : "containerStatuses")) {
				String waiting = str(s, "state", "waiting", "reason");
				if ((waiting != null && STUCK_WAITING.contains(waiting)) || crashLooping(pod, init, s)) return podProblem(pod);
			}
		}
		return null;
	}

	/**
	 * Whether a container that has been restarted before has ended again and is
	 * to be restarted. A crash loop shows this way first, for a minute or more
	 * of each back-off, and only then as waiting with {@code CrashLoopBackOff}.
	 */
	private static boolean crashLooping(ACell pod, boolean init, ACell s) {
		String phase = str(pod, "status", "phase");
		if ("Failed".equals(phase) || "Succeeded".equals(phase)) return false;
		if (KubeObject.at(s, "state", "terminated") == null || num(s, 0, "restartCount") == 0) return false;
		String own = null;
		for (ACell c : list(pod, "spec", init ? "initContainers" : "containers")) if (str(s, "name").equals(str(c, "name"))) own = str(c, "restartPolicy");
		String policy = own != null ? own : str(pod, "spec", "restartPolicy");
		if ("Never".equals(policy)) return false;
		// An init container that is not a sidecar, one with a policy of its own, is done once it succeeds
		boolean onlyOnFailure = "OnFailure".equals(policy) || (own == null && init);
		return !onlyOnFailure || num(s, 0, "state", "terminated", "exitCode") != 0;
	}

	/** A container that is waiting, or ended other than by completing, in a few words; else null. */
	private static String containerProblem(ACell pod, boolean init, ACell s) {
		String what = init ? "init container " : "container ";
		String container = str(s, "name");
		long restarts = num(s, 0, "restartCount");
		String waiting = str(s, "state", "waiting", "reason");
		if (waiting != null) {
			String message = str(s, "state", "waiting", "message");
			return what + container + " " + waiting + (message == null ? "" : ": " + clip(message)) + lastRun(s, restarts);
		}
		String terminated = str(s, "state", "terminated", "reason");
		if (crashLooping(pod, init, s)) {
			return what + container + WAITS_TO_RESTART + (terminated == null ? "" : ", last run " + terminated)
				+ " (exit code " + num(s, 0, "state", "terminated", "exitCode") + ")" + lastRun(null, restarts);
		}
		if (terminated != null && !"Completed".equals(terminated)) {
			long code = num(s, -1, "state", "terminated", "exitCode");
			return what + container + " terminated: " + terminated + (code < 0 ? "" : " (exit code " + code + ")") + lastRun(s, restarts);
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

	/** {@code " (Reason: message)"} from a condition or a status, or as much of it as it has. */
	static String reasonOf(ACell condition) {
		String reason = str(condition, "reason");
		String message = str(condition, "message");
		if (reason == null && message == null) return "";
		if (message == null) return " (" + reason + ")";
		return " (" + (reason == null ? "" : reason + ": ") + clip(message) + ")";
	}

	/** A container in a crash loop, between its runs. */
	public static final String WAITS_TO_RESTART = " keeps ending and waits to be restarted";

	static final int MAX_MESSAGE = 200;

	static String clip(String message) {
		String m = message.strip();
		return m.length() > MAX_MESSAGE ? m.substring(0, MAX_MESSAGE) + "…" : m;
	}
}
