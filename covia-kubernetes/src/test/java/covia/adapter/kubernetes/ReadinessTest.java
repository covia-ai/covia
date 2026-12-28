package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.util.JSON;
import covia.adapter.kubernetes.Readiness.Goal;
import covia.adapter.kubernetes.Readiness.State;
import covia.exception.InvalidInputException;

/** When an object counts as ready, deleted or in a condition, as kubectl rollout status and kubectl wait judge it. */
class ReadinessTest {

	private static ResourceType type(String group, String kind) {
		return new ResourceType(group, "v1", kind, kind.toLowerCase() + "s", kind.toLowerCase(), List.of(), true, false);
	}

	private static final ResourceType DEPLOYMENT = type("apps", "Deployment");
	private static final ResourceType STATEFUL_SET = type("apps", "StatefulSet");
	private static final ResourceType DAEMON_SET = type("apps", "DaemonSet");
	private static final ResourceType POD = type("", "Pod");
	private static final ResourceType JOB = type("batch", "Job");
	private static final ResourceType CLAIM = type("", "PersistentVolumeClaim");
	private static final ResourceType SERVICE = type("", "Service");
	private static final ResourceType CERTIFICATE = type("cert-manager.io", "Certificate");

	private static State ready(ResourceType type, String json) {
		return Readiness.judge(Goal.READY, type, JSON.parse(json)).state();
	}

	@Test
	void aDeploymentIsReadyWhenItsRolloutIsComplete() {
		String spec = "\"metadata\":{\"generation\":3},\"spec\":{\"replicas\":3}";
		assertEquals(State.WAITING, ready(DEPLOYMENT, "{" + spec + ",\"status\":{\"observedGeneration\":2,"
			+ "\"replicas\":3,\"updatedReplicas\":3,\"availableReplicas\":3}}"), "the controller has not seen the change");
		assertEquals(State.WAITING, ready(DEPLOYMENT, "{" + spec + ",\"status\":{\"observedGeneration\":3,"
			+ "\"replicas\":3,\"updatedReplicas\":2,\"availableReplicas\":3}}"), "not every replica updated");
		assertEquals(State.WAITING, ready(DEPLOYMENT, "{" + spec + ",\"status\":{\"observedGeneration\":3,"
			+ "\"replicas\":4,\"updatedReplicas\":3,\"availableReplicas\":3}}"), "an old replica is still there");
		assertEquals(State.WAITING, ready(DEPLOYMENT, "{" + spec + ",\"status\":{\"observedGeneration\":3,"
			+ "\"replicas\":3,\"updatedReplicas\":3,\"availableReplicas\":2}}"), "an updated replica is not available");
		assertEquals(State.MET, ready(DEPLOYMENT, "{" + spec + ",\"status\":{\"observedGeneration\":3,"
			+ "\"replicas\":3,\"updatedReplicas\":3,\"availableReplicas\":3}}"));
		assertEquals(State.MET, ready(DEPLOYMENT, "{\"metadata\":{\"generation\":1},\"spec\":{\"replicas\":0},"
			+ "\"status\":{\"observedGeneration\":1}}"), "scaled to nothing");
		assertEquals(State.FAILED, ready(DEPLOYMENT, "{" + spec + ",\"status\":{\"observedGeneration\":3,"
			+ "\"conditions\":[{\"type\":\"Progressing\",\"status\":\"False\",\"reason\":\"ProgressDeadlineExceeded\"}]}}"));
	}

	@Test
	void aStatefulSetWaitsForItsNewRevision() {
		String spec = "\"metadata\":{\"generation\":1},\"spec\":{\"replicas\":2}";
		assertEquals(State.WAITING, ready(STATEFUL_SET, "{" + spec + ",\"status\":{\"observedGeneration\":1,\"readyReplicas\":1}}"));
		assertEquals(State.WAITING, ready(STATEFUL_SET, "{" + spec + ",\"status\":{\"observedGeneration\":1,\"readyReplicas\":2,"
			+ "\"updatedReplicas\":1,\"currentRevision\":\"a\",\"updateRevision\":\"b\"}}"));
		assertEquals(State.MET, ready(STATEFUL_SET, "{" + spec + ",\"status\":{\"observedGeneration\":1,\"readyReplicas\":2,"
			+ "\"updatedReplicas\":2,\"currentRevision\":\"b\",\"updateRevision\":\"b\"}}"));
		assertEquals(State.MET, ready(STATEFUL_SET, "{\"metadata\":{\"generation\":1},\"spec\":{\"replicas\":2,"
			+ "\"updateStrategy\":{\"type\":\"RollingUpdate\",\"rollingUpdate\":{\"partition\":1}}},"
			+ "\"status\":{\"observedGeneration\":1,\"readyReplicas\":2,\"updatedReplicas\":1,"
			+ "\"currentRevision\":\"a\",\"updateRevision\":\"b\"}}"), "a partition holds back the pods below it");
	}

	@Test
	void aDaemonSetWaitsForEveryNode() {
		String meta = "\"metadata\":{\"generation\":1}";
		assertEquals(State.WAITING, ready(DAEMON_SET, "{" + meta + ",\"status\":{\"observedGeneration\":1,"
			+ "\"desiredNumberScheduled\":3,\"updatedNumberScheduled\":2,\"numberAvailable\":3}}"));
		assertEquals(State.MET, ready(DAEMON_SET, "{" + meta + ",\"status\":{\"observedGeneration\":1,"
			+ "\"desiredNumberScheduled\":3,\"updatedNumberScheduled\":3,\"numberAvailable\":3}}"));
		assertEquals(State.MET, ready(DAEMON_SET, "{" + meta + ",\"spec\":{\"updateStrategy\":{\"type\":\"OnDelete\"}},"
			+ "\"status\":{\"observedGeneration\":1,\"desiredNumberScheduled\":3,\"updatedNumberScheduled\":1,\"numberAvailable\":3}}"),
			"its pods are updated only as someone deletes them");
	}

	@Test
	void aPausedRolloutSaysItIsPaused() {
		String json = "{\"metadata\":{\"generation\":1},\"spec\":{\"replicas\":3,\"paused\":true},\"status\":{\"observedGeneration\":1,"
			+ "\"replicas\":3,\"updatedReplicas\":1,\"availableReplicas\":3}}";
		Readiness.Verdict v = Readiness.judge(Goal.READY, DEPLOYMENT, JSON.parse(json));
		assertEquals(State.WAITING, v.state());
		assertTrue(v.detail().endsWith(Readiness.PAUSED), v.detail());
	}

	@Test
	void podsJobsClaimsAndServices() {
		assertEquals(State.MET, ready(POD, "{\"status\":{\"phase\":\"Running\",\"conditions\":[{\"type\":\"Ready\",\"status\":\"True\"}]}}"));
		assertEquals(State.WAITING, ready(POD, "{\"status\":{\"phase\":\"Pending\"}}"));
		assertEquals(State.FAILED, ready(POD, "{\"status\":{\"phase\":\"Failed\"}}"));
		assertEquals(State.FAILED, ready(POD, "{\"status\":{\"phase\":\"Succeeded\"}}"), "a finished pod will never be ready");
		assertEquals(State.MET, ready(JOB, "{\"status\":{\"conditions\":[{\"type\":\"Complete\",\"status\":\"True\"}]}}"));
		assertEquals(State.FAILED, ready(JOB, "{\"status\":{\"conditions\":[{\"type\":\"Failed\",\"status\":\"True\"}]}}"));
		assertEquals(State.WAITING, ready(JOB, "{\"status\":{\"active\":1}}"));
		assertEquals(State.MET, ready(CLAIM, "{\"status\":{\"phase\":\"Bound\"}}"));
		assertEquals(State.WAITING, ready(CLAIM, "{\"status\":{\"phase\":\"Pending\"}}"));
		assertEquals(State.MET, ready(SERVICE, "{\"spec\":{\"type\":\"ClusterIP\"}}"));
		assertEquals(State.WAITING, ready(SERVICE, "{\"spec\":{\"type\":\"LoadBalancer\"},\"status\":{\"loadBalancer\":{}}}"));
		assertEquals(State.MET, ready(SERVICE, "{\"spec\":{\"type\":\"LoadBalancer\"},"
			+ "\"status\":{\"loadBalancer\":{\"ingress\":[{\"ip\":\"203.0.113.7\"}]}}}"));
	}

	@Test
	void anyOtherKindIsReadyByItsReadyCondition() {
		assertEquals(State.WAITING, ready(CERTIFICATE, "{\"status\":{}}"));
		assertEquals(State.WAITING, ready(CERTIFICATE, "{\"status\":{\"conditions\":[{\"type\":\"Ready\",\"status\":\"False\"}]}}"));
		assertEquals(State.MET, ready(CERTIFICATE, "{\"status\":{\"conditions\":[{\"type\":\"Ready\",\"status\":\"True\"}]}}"));
	}

	@Test
	void goalsAreReadAsKubectlWritesThem() {
		assertEquals(Goal.READY, Goal.parse(null));
		assertEquals(Goal.DELETED, Goal.parse("Deleted"));
		Goal available = Goal.parse("condition=Available");
		assertEquals("Available=True", available.describe());
		assertEquals("Ready=False", Goal.parse("condition=Ready=False").describe());
		for (String bad : List.of("healthy", "condition=", "condition==True", "condition=Ready=")) {
			InvalidInputException e = assertThrows(InvalidInputException.class, () -> Goal.parse(bad), bad);
			assertEquals(Readiness.BAD_FOR, e.getMessage());
		}
		ACell deployment = JSON.parse("{\"status\":{\"conditions\":[{\"type\":\"Available\",\"status\":\"True\"}]}}");
		assertEquals(State.MET, Readiness.judge(available, DEPLOYMENT, deployment).state());
		assertEquals(State.WAITING, Readiness.judge(Goal.parse("condition=Available=False"), DEPLOYMENT, deployment).state());
		assertEquals(State.MET, Readiness.judge(Goal.DELETED, DEPLOYMENT, null).state());
		assertEquals(State.WAITING, Readiness.judge(Goal.DELETED, DEPLOYMENT, deployment).state());
	}

	@Test
	void aPodsProblemCarriesWhatTheClusterSaid() {
		assertNull(Readiness.podProblem(JSON.parse("""
			{"status":{"phase":"Running","containerStatuses":[{"name":"app","ready":true,"state":{"running":{}}}]}}""")));
		String pulling = Readiness.podProblem(JSON.parse("""
			{"status":{"phase":"Pending","containerStatuses":[{"name":"app","ready":false,
			 "state":{"waiting":{"reason":"ImagePullBackOff","message":"Back-off pulling image nginx:nope"}}}]}}"""));
		assertTrue(pulling.contains("app") && pulling.contains("ImagePullBackOff") && pulling.contains("nginx:nope"), pulling);
		String crashing = Readiness.podProblem(JSON.parse("""
			{"status":{"phase":"Running","containerStatuses":[{"name":"app","ready":false,"restartCount":4,
			 "state":{"waiting":{"reason":"CrashLoopBackOff"}},"lastState":{"terminated":{"reason":"OOMKilled"}}}]}}"""));
		assertTrue(crashing.contains("CrashLoopBackOff") && crashing.contains("OOMKilled") && crashing.contains("4"), crashing);
		String unscheduled = Readiness.podProblem(JSON.parse("""
			{"status":{"phase":"Pending","conditions":[{"type":"PodScheduled","status":"False","reason":"Unschedulable",
			 "message":"0/3 nodes are available: 3 Insufficient cpu."}]}}"""));
		assertTrue(unscheduled.contains("Insufficient cpu"), unscheduled);
		String init = Readiness.podProblem(JSON.parse("""
			{"status":{"phase":"Pending","initContainerStatuses":[{"name":"migrate","ready":false,"state":{"running":{}}}],
			 "containerStatuses":[{"name":"app","ready":false,"state":{"waiting":{"reason":"PodInitializing"}}}]}}"""));
		assertTrue(init.contains("migrate"), "an unfinished init container explains the rest: " + init);
		// A readiness gate, or a node that stopped answering, makes a pod unready while its containers stay ready
		String gated = Readiness.podProblem(JSON.parse("""
			{"status":{"phase":"Running","conditions":[{"type":"Ready","status":"False","reason":"ReadinessGatesNotReady"}],
			 "containerStatuses":[{"name":"app","ready":true,"state":{"running":{}}}]}}"""));
		assertTrue(gated != null && gated.contains("ReadinessGatesNotReady"), gated);
	}

	/** A pod whose container {@code c}, of {@code kind}, has ended with {@code exitCode} after {@code restarts} restarts. */
	private static ACell ended(String kind, String podPolicy, String ownPolicy, int exitCode, int restarts) {
		return JSON.parse("""
			{"spec":{"restartPolicy":"%s","%s":[{"name":"c"%s}]},
			 "status":{"phase":"Running","%s":[{"name":"c","ready":false,"restartCount":%d,
			  "state":{"terminated":{"reason":"%s","exitCode":%d}}}]}}""".formatted(podPolicy, kind,
			ownPolicy == null ? "" : ",\"restartPolicy\":\"" + ownPolicy + "\"", kind.replaceFirst("s$", "Statuses"),
			restarts, exitCode == 0 ? "Completed" : "Error", exitCode));
	}

	@Test
	void aContainerBetweenTheRunsOfACrashLoopIsFailingOutright() {
		// As Kubernetes 1.37 shows it: ended, with no CrashLoopBackOff until just before the next run
		String problem = Readiness.failingOutright(ended("containers", "Always", null, 3, 5));
		assertTrue(problem != null && problem.contains("c" + Readiness.WAITS_TO_RESTART) && problem.contains("exit code 3")
			&& problem.contains("5"), problem);
		assertTrue(Readiness.failingOutright(ended("containers", "Always", null, 0, 5)) != null, "ending well is no better under Always");
		assertTrue(Readiness.failingOutright(ended("containers", "OnFailure", null, 1, 2)) != null);
		assertTrue(Readiness.failingOutright(ended("initContainers", "Always", null, 1, 2)) != null);
		assertTrue(Readiness.failingOutright(ended("initContainers", "Never", "Always", 0, 2)) != null, "a sidecar");
		// Its first end is restarted at once, and these are not restarted at all
		assertNull(Readiness.failingOutright(ended("containers", "Always", null, 1, 0)));
		assertNull(Readiness.failingOutright(ended("containers", "OnFailure", null, 0, 2)));
		assertNull(Readiness.failingOutright(ended("containers", "Never", null, 1, 2)));
		assertNull(Readiness.failingOutright(ended("initContainers", "Always", null, 0, 2)));
	}
}
