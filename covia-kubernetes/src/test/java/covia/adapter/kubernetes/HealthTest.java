package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.kubernetes.Health.Finding;
import covia.adapter.kubernetes.Health.Level;
import covia.adapter.kubernetes.Health.Report;

/**
 * How a survey of a cluster is judged: what is a problem, what is still in
 * progress, what is fine, and which Warning events are reported.
 */
class HealthTest {

	private static final long NOW = Instant.parse("2026-06-01T12:00:00Z").toEpochMilli();
	private static final long HOUR = 3600;

	private static String ago(long seconds) {
		return Instant.ofEpochMilli(NOW - seconds * 1000).toString();
	}

	/** A survey of the whole cluster that read every part completely, except those in {@code unread}. */
	private static Survey survey(Set<Survey.Part> unread, String... objects) {
		Map<String, List<AMap<AString, ACell>>> byKind = new LinkedHashMap<>();
		for (String json : objects) {
			AMap<AString, ACell> o = RT.castMap(JSON.parse(json));
			byKind.computeIfAbsent(String.valueOf(o.get(KubeFields.KIND)), k -> new ArrayList<>()).add(o);
		}
		Set<String> covered = new HashSet<>();
		for (Survey.Part p : Survey.PARTS) if (!unread.contains(p)) covered.add(p.kind() + "/");
		return new Survey(Scope.cluster(), byKind, covered, List.of());
	}

	private static Report judge(String... objects) {
		return Health.judge(survey(Set.of(), objects), NOW, HOUR);
	}

	private static Finding only(Report report) {
		assertEquals(1, report.findings().size(), report.findings().toString());
		return report.findings().get(0);
	}

	private static String deployment(String name, int replicas, int updated, int available) {
		return """
			{"kind":"Deployment","metadata":{"name":"%s","namespace":"shop","generation":1},
			 "spec":{"replicas":%d},"status":{"observedGeneration":1,"replicas":%d,"updatedReplicas":%d,"availableReplicas":%d}}"""
			.formatted(name, replicas, updated, updated, available);
	}

	private static String replicaSet(String name, String deployment) {
		return """
			{"kind":"ReplicaSet","metadata":{"name":"%s","namespace":"shop",
			 "ownerReferences":[{"kind":"Deployment","name":"%s","controller":true}]}}""".formatted(name, deployment);
	}

	/** A pod of {@code ownerKind ownerName} in shop with {@code status}. */
	private static String pod(String name, String ownerKind, String ownerName, String status) {
		String owner = ownerKind == null ? "" : ",\"ownerReferences\":[{\"kind\":\"%s\",\"name\":\"%s\",\"controller\":true}]"
			.formatted(ownerKind, ownerName);
		return "{\"kind\":\"Pod\",\"metadata\":{\"name\":\"%s\",\"namespace\":\"shop\",\"creationTimestamp\":\"%s\"%s},\"status\":%s}"
			.formatted(name, ago(2 * HOUR), owner, status);
	}

	private static final String READY = """
		{"phase":"Running","conditions":[{"type":"Ready","status":"True"}],"containerStatuses":[{"name":"app","ready":true,"state":{"running":{}}}]}""";

	private static String crashLooping() {
		return """
			{"phase":"Running","conditions":[{"type":"Ready","status":"False","lastTransitionTime":"%s"}],
			 "containerStatuses":[{"name":"app","ready":false,"restartCount":12,
			   "state":{"waiting":{"reason":"CrashLoopBackOff","message":"back-off 5m0s restarting failed container"}},
			   "lastState":{"terminated":{"reason":"OOMKilled","exitCode":137}}}]}""".formatted(ago(60));
	}

	private static String starting(long unreadyFor) {
		return """
			{"phase":"Pending","conditions":[{"type":"Ready","status":"False","lastTransitionTime":"%s"}],
			 "containerStatuses":[{"name":"app","ready":false,"state":{"waiting":{"reason":"ContainerCreating"}}}]}"""
			.formatted(ago(unreadyFor));
	}

	@Test
	void aPodFailingOutrightMakesItsDeploymentOneProblem() {
		Finding f = only(judge(deployment("web", 2, 2, 1), replicaSet("web-5d8f", "web"),
			pod("web-5d8f-a", "ReplicaSet", "web-5d8f", READY),
			pod("web-5d8f-b", "ReplicaSet", "web-5d8f", crashLooping())));
		assertEquals(Level.PROBLEM, f.level());
		assertEquals("Deployment", f.kind());
		assertEquals("web", f.name());
		assertEquals(1, f.pods().size(), "only the pod that explains it");
		assertTrue(f.pods().get(0).startsWith("web-5d8f-b ("), f.pods().toString());
	}

	@Test
	void aRolloutUnderwayIsInProgressUntilItHasTakenTooLong() {
		Finding young = only(judge(deployment("web", 2, 1, 1), replicaSet("web-6a", "web"),
			pod("web-6a-a", "ReplicaSet", "web-6a", READY), pod("web-6a-b", "ReplicaSet", "web-6a", starting(120))));
		assertEquals(Level.IN_PROGRESS, young.level());
		assertEquals(120L, young.forSeconds());

		Finding old = only(judge(deployment("web", 2, 1, 1), replicaSet("web-6a", "web"),
			pod("web-6a-a", "ReplicaSet", "web-6a", READY),
			pod("web-6a-b", "ReplicaSet", "web-6a", starting(Health.GRACE_SECONDS + 60))));
		assertEquals(Level.PROBLEM, old.level());
	}

	@Test
	void aShortfallNoPodExplainsCountsFromTheLastChangeOrAPodBeingReplaced() {
		// Pods that cannot be created leave nothing unready to count from, so the object's last change says how long
		String statefulSet = """
			{"kind":"StatefulSet","metadata":{"name":"db","namespace":"shop","generation":1,
			 "managedFields":[{"manager":"kubectl","operation":"Update","time":"%s"}]},
			 "spec":{"replicas":2},"status":{"observedGeneration":1,"readyReplicas":1}}""";
		String member = pod("db-0", "StatefulSet", "db", READY);
		assertEquals(Level.PROBLEM, only(judge(statefulSet.formatted(ago(HOUR)), member)).level());
		assertEquals(Level.IN_PROGRESS, only(judge(statefulSet.formatted(ago(60)), member)).level());

		String replaced = """
			{"kind":"Pod","metadata":{"name":"db-1","namespace":"shop","deletionTimestamp":"%s","deletionGracePeriodSeconds":30,
			 "ownerReferences":[{"kind":"StatefulSet","name":"db","controller":true}]},"status":%s}""".formatted(ago(10), READY);
		Finding rolling = only(judge(statefulSet.formatted(ago(HOUR)), member, replaced));
		assertEquals(Level.IN_PROGRESS, rolling.level(), "a pod being replaced is progress");
		assertEquals(40L, rolling.forSeconds());
	}

	@Test
	void aDeploymentPastItsProgressDeadlineIsAProblem() {
		Finding f = only(judge("""
			{"kind":"Deployment","metadata":{"name":"stuck","namespace":"shop","generation":2},"spec":{"replicas":1},
			 "status":{"observedGeneration":2,"conditions":[{"type":"Progressing","status":"False","reason":"ProgressDeadlineExceeded"}]}}"""));
		assertEquals(Level.PROBLEM, f.level());
	}

	@Test
	void podsAreFoundByTheirTemplateHashWhenReplicaSetsWereNotRead() {
		String labelled = """
			{"kind":"Pod","metadata":{"name":"web-5d8f-b","namespace":"shop","labels":{"pod-template-hash":"5d8f"},
			 "ownerReferences":[{"kind":"ReplicaSet","name":"web-5d8f","controller":true}]},"status":%s}""".formatted(crashLooping());
		Finding f = only(Health.judge(survey(Set.of(Survey.REPLICA_SETS), deployment("web", 1, 1, 0), labelled), NOW, HOUR));
		assertEquals("Deployment", f.kind());
		assertEquals(1, f.pods().size());
	}

	@Test
	void aHealthyWorkloadWithARecentRestartIsReportedWithinSince() {
		String restarted = """
			{"phase":"Running","conditions":[{"type":"Ready","status":"True"}],
			 "containerStatuses":[{"name":"app","ready":true,"restartCount":3,"state":{"running":{}},
			   "lastState":{"terminated":{"reason":"OOMKilled","exitCode":137,"finishedAt":"%s"}}}]}""".formatted(ago(300));
		String[] cluster = { deployment("web", 1, 1, 1), replicaSet("web-5d8f", "web"), pod("web-5d8f-a", "ReplicaSet", "web-5d8f", restarted) };
		Finding f = only(Health.judge(survey(Set.of(), cluster), NOW, HOUR));
		assertEquals(Level.PROBLEM, f.level());
		assertEquals(Health.PODS_RESTARTED.formatted("1h"), f.problem());
		assertEquals(1, f.pods().size());
		assertTrue(Health.judge(survey(Set.of(), cluster), NOW, 120).findings().isEmpty(), "the restart was before since");
	}

	@Test
	void jobsAreJudgedByTheirConditionsAndRunningPods() {
		Finding failed = only(judge("""
			{"kind":"Job","metadata":{"name":"nightly-1","namespace":"shop",
			 "ownerReferences":[{"kind":"CronJob","name":"nightly","controller":true}]},
			 "status":{"conditions":[{"type":"Failed","status":"True","reason":"BackoffLimitExceeded"}]}}"""));
		assertEquals(Level.PROBLEM, failed.level());
		assertEquals("CronJob nightly", failed.owner());

		String running = "{\"kind\":\"Job\",\"metadata\":{\"name\":\"import\",\"namespace\":\"shop\"},\"status\":{\"active\":1}}";
		String pulling = """
			{"phase":"Pending","containerStatuses":[{"name":"app","ready":false,
			 "state":{"waiting":{"reason":"ImagePullBackOff","message":"Back-off pulling image"}}}]}""";
		Finding stuck = only(judge(running, pod("import-x", "Job", "import", pulling)));
		assertEquals("Job", stuck.kind());
		assertEquals(Level.PROBLEM, stuck.level());

		String complete = "{\"kind\":\"Job\",\"metadata\":{\"name\":\"done\",\"namespace\":\"shop\"},"
			+ "\"status\":{\"conditions\":[{\"type\":\"Complete\",\"status\":\"True\"}]}}";
		assertTrue(judge(complete, pod("done-x", "Job", "done", "{\"phase\":\"Succeeded\"}")).findings().isEmpty());
	}

	@Test
	void podsThatCannotRunAreSaidToBeSoWhileEnoughOthersServe() {
		Finding f = only(judge(deployment("web", 1, 1, 1), replicaSet("web-5d8f", "web"),
			pod("web-5d8f-a", "ReplicaSet", "web-5d8f", READY),
			pod("web-5d8f-b", "ReplicaSet", "web-5d8f", crashLooping())));
		assertEquals(Level.PROBLEM, f.level());
		assertEquals(Health.PODS_CANNOT_RUN, f.problem());
	}

	@Test
	void aFailedJobIsAProblemUntilItsCronJobSucceedsAgain() {
		String cron = """
			{"kind":"CronJob","metadata":{"name":"nightly","namespace":"shop"},"status":{"lastSuccessfulTime":"%s"}}""";
		String failed = """
			{"kind":"Job","metadata":{"name":"nightly-1","namespace":"shop",
			 "ownerReferences":[{"kind":"CronJob","name":"nightly","controller":true}]},
			 "status":{"conditions":[{"type":"Failed","status":"True","reason":"BackoffLimitExceeded","lastTransitionTime":"%s"}]}}"""
			.formatted(ago(2 * HOUR));
		Finding job = only(judge(cron.formatted(ago(3 * HOUR)), failed));
		assertEquals("Job", job.kind(), "it last succeeded before this failure");
		assertEquals(2 * HOUR, job.forSeconds(), "since it failed");
		assertTrue(judge(cron.formatted(ago(HOUR)), failed).findings().isEmpty(), "a later run succeeded");
	}

	@Test
	void aPodOfItsOwnIsJudgedOnItsOwn() {
		Finding evicted = only(judge(pod("lone", null, null,
			"{\"phase\":\"Failed\",\"reason\":\"Evicted\",\"message\":\"The node was low on resource: memory.\"}")));
		assertEquals(Level.PROBLEM, evicted.level());
		assertTrue(evicted.problem().contains("Evicted"), evicted.problem());
		assertNull(evicted.owner());

		assertTrue(judge(pod("batch", null, null, "{\"phase\":\"Succeeded\"}")).findings().isEmpty());

		String unschedulable = """
			{"phase":"Pending","conditions":[{"type":"PodScheduled","status":"False","reason":"Unschedulable",
			 "message":"0/3 nodes are available"},{"type":"Ready","status":"False","lastTransitionTime":"%s"}]}""";
		assertEquals(Level.IN_PROGRESS, only(judge(pod("waiting", null, null, unschedulable.formatted(ago(60))))).level(),
			"a cluster autoscaler may yet add a node");
		assertEquals(Level.PROBLEM, only(judge(pod("waiting", null, null, unschedulable.formatted(ago(HOUR))))).level());

		Finding mirror = only(judge(pod("kube-proxy-x", "Node", "node-1", crashLooping())));
		assertEquals("Node node-1", mirror.owner(), "an owner that is not judged is named");
	}

	@Test
	void aPodStuckTerminatingIsAProblem() {
		String stuck = """
			{"kind":"Pod","metadata":{"name":"old","namespace":"shop","deletionTimestamp":"%s"},"status":{"phase":"Running"}}""";
		Finding f = only(judge(stuck.formatted(ago(HOUR))));
		assertEquals(Level.PROBLEM, f.level());
		assertTrue(judge(stuck.formatted(ago(30))).findings().isEmpty(), "still within its grace period");
	}

	@Test
	void claimsAreAProblemWhenTheirVolumeIsLostOrNeverComes() {
		String classes = """
			{"kind":"StorageClass","metadata":{"name":"standard","annotations":{"storageclass.kubernetes.io/is-default-class":"true"}},
			 "volumeBindingMode":"WaitForFirstConsumer"}""";
		String immediate = "{\"kind\":\"StorageClass\",\"metadata\":{\"name\":\"fast\"}}";
		String claim = """
			{"kind":"PersistentVolumeClaim","metadata":{"name":"%s","namespace":"shop","creationTimestamp":"%s"},
			 "spec":{%s},"status":{"phase":"%s"}}""";
		assertEquals(Level.PROBLEM, only(judge(claim.formatted("lost", ago(HOUR), "", "Lost"))).level());
		assertTrue(judge(classes, claim.formatted("later", ago(HOUR), "", "Pending")).findings().isEmpty(),
			"the default class binds when a pod first uses the claim");
		assertEquals(Level.PROBLEM, only(judge(immediate, claim.formatted("data", ago(HOUR), "\"storageClassName\":\"fast\"", "Pending"))).level());
		assertEquals(Level.IN_PROGRESS, only(judge(immediate, claim.formatted("data", ago(60), "\"storageClassName\":\"fast\"", "Pending"))).level());
		assertEquals(Level.PROBLEM, only(judge(claim.formatted("data", ago(HOUR), "\"storageClassName\":\"gone\"", "Pending"))).level(),
			"a class that does not exist never provisions");
		assertTrue(Health.judge(survey(Set.of(Survey.STORAGE_CLASSES), claim.formatted("data", ago(HOUR), "\"storageClassName\":\"fast\"", "Pending")),
			NOW, HOUR).findings().isEmpty(), "unknown classes are not guessed at");
	}

	@Test
	void aServiceWithNothingToServeIsAProblem() {
		String svc = """
			{"kind":"Service","metadata":{"name":"api","namespace":"shop","creationTimestamp":"%s"},
			 "spec":{"type":"%s","selector":{"app":"api"}}%s}""";
		String slice = """
			{"kind":"EndpointSlice","metadata":{"name":"api-x","namespace":"shop","labels":{"kubernetes.io/service-name":"api"}},
			 "endpoints":[{"addresses":["10.0.0.9"],"conditions":{"ready":%s}}]}""";
		String clusterIp = svc.formatted(ago(HOUR), "ClusterIP", "");
		assertEquals(Level.PROBLEM, only(judge(clusterIp)).level(), "no pod matches its selector");
		assertEquals(Level.PROBLEM, only(judge(clusterIp, slice.formatted("false"))).level());
		assertTrue(judge(clusterIp, slice.formatted("true")).findings().isEmpty());
		assertTrue(Health.judge(survey(Set.of(Survey.ENDPOINT_SLICES), clusterIp), NOW, HOUR).findings().isEmpty(),
			"endpoints that were not read are not taken as none");

		String balancer = svc.formatted(ago(60), "LoadBalancer", "");
		Finding pending = only(judge(balancer, slice.formatted("true")));
		assertEquals(Level.IN_PROGRESS, pending.level());
		assertEquals(Health.NO_LB_ADDRESS, pending.problem());
	}

	@Test
	void aServiceWhoseWorkloadIsScaledToNothingNamesIt() {
		Finding f = only(judge("""
			{"kind":"Deployment","metadata":{"name":"web","namespace":"shop","generation":1},
			 "spec":{"replicas":0,"template":{"metadata":{"labels":{"app":"api","tier":"front"}}}},"status":{"observedGeneration":1}}""", """
			{"kind":"Service","metadata":{"name":"api","namespace":"shop"},"spec":{"selector":{"app":"api"}}}"""));
		assertEquals(Level.PROBLEM, f.level());
		assertEquals(Health.SCALED_TO_NOTHING.formatted("Deployment web"), f.problem());
	}

	@Test
	void aServicePortNoContainerHasIsAProblemThoughItsPodsAreReady() {
		// Kubernetes lists such pods as ready endpoints, in a slice without ports
		String svc = """
			{"kind":"Service","metadata":{"name":"api","namespace":"shop"},
			 "spec":{"selector":{"app":"api"},"ports":[{"port":80,"targetPort":"http"}]}}""";
		String slice = """
			{"kind":"EndpointSlice","metadata":{"name":"api-x","namespace":"shop","labels":{"kubernetes.io/service-name":"api"}},
			 "endpoints":[{"addresses":["10.0.0.9"],"conditions":{"ready":true}}],"ports":%s}""";
		String pod = """
			{"kind":"Pod","metadata":{"name":"api-1","namespace":"shop","labels":{"app":"api"},"creationTimestamp":"%s"},"status":%s}"""
			.formatted(ago(HOUR), READY);
		Finding f = only(judge(svc, slice.formatted("[]"), pod));
		assertEquals(Level.PROBLEM, f.level());
		assertEquals(Health.NO_SUCH_PORT.formatted("app=api", "http"), f.problem());
		assertTrue(judge(svc, slice.formatted("[{\"name\":\"\",\"port\":8080}]"), pod).findings().isEmpty());
	}

	@Test
	void readyPodsThatAreNotYetEndpointsAreNotCalledUnready() {
		String svc = "{\"kind\":\"Service\",\"metadata\":{\"name\":\"api\",\"namespace\":\"shop\"},\"spec\":{\"selector\":{\"app\":\"api\"}}}";
		String pod = """
			{"kind":"Pod","metadata":{"name":"api-1","namespace":"shop","labels":{"app":"api"},"creationTimestamp":"%s"},
			 "status":{"phase":"Running","conditions":[{"type":"Ready","status":"True","lastTransitionTime":"%s"}],
			  "containerStatuses":[{"name":"app","ready":true,"state":{"running":{}}}]}}""".formatted(ago(HOUR), ago(5));
		Finding f = only(judge(svc, pod));
		assertEquals(Level.IN_PROGRESS, f.level(), "its controller is about to add it");
		assertEquals(Health.NOT_ENDPOINTS.formatted(1, "app=api"), f.problem());
	}

	@Test
	void aNodeNotReadyUnderPressureOrCordonedIsOneProblem() {
		Finding f = only(judge("""
			{"kind":"Node","metadata":{"name":"node-2"},"spec":{"unschedulable":true},
			 "status":{"conditions":[{"type":"Ready","status":"False","reason":"KubeletNotReady","lastTransitionTime":"%s"},
			   {"type":"DiskPressure","status":"True"},{"type":"MemoryPressure","status":"False"}]}}""".formatted(ago(600))));
		assertEquals(Level.PROBLEM, f.level());
		assertNull(f.namespace());
		assertTrue(f.problem().contains(Health.NODE_NOT_READY) && f.problem().contains("DiskPressure")
			&& f.problem().contains(Health.CORDONED) && !f.problem().contains("MemoryPressure"), f.problem());
		assertEquals(600L, f.forSeconds());
		assertTrue(judge("{\"kind\":\"Node\",\"metadata\":{\"name\":\"node-1\"},"
			+ "\"status\":{\"conditions\":[{\"type\":\"Ready\",\"status\":\"True\"}]}}").findings().isEmpty());
	}

	@Test
	void warningsWithinSinceAreReportedNewestFirst() {
		String core = """
			{"kind":"Event","type":"Warning","reason":"BackOff","message":"Back-off restarting failed container",
			 "count":31,"lastTimestamp":"%s","involvedObject":{"kind":"Pod","namespace":"shop","name":"web-1"}}""";
		String newStyle = """
			{"kind":"Event","type":"Warning","reason":"FailedScheduling","eventTime":"%s",
			 "involvedObject":{"kind":"Pod","namespace":"shop","name":"web-2"}}""";
		String normal = """
			{"kind":"Event","type":"Normal","reason":"Pulled","lastTimestamp":"%s","involvedObject":{"kind":"Pod","name":"web-1"}}""";
		Report r = judge(core.formatted(ago(600)), newStyle.formatted(ago(60)), core.formatted(ago(2 * HOUR)), normal.formatted(ago(10)));
		assertEquals(2, r.warningTotal());
		assertEquals("Pod shop/web-2", r.warnings().get(0).object(), "written through events.k8s.io, so only eventTime says when");
		assertEquals(31, r.warnings().get(1).count());

		String[] many = new String[Health.MAX_WARNINGS + 5];
		for (int i = 0; i < many.length; i++) many[i] = core.formatted(ago(i + 1));
		Report capped = judge(many);
		assertEquals(Health.MAX_WARNINGS, capped.warnings().size());
		assertEquals(many.length, capped.warningTotal());
	}

	@Test
	void aLongListOfProblemsIsCutAndSaysHowManyThereAre() {
		String[] nodes = new String[Health.MAX_FINDINGS + 3];
		for (int i = 0; i < nodes.length; i++) {
			nodes[i] = "{\"kind\":\"Node\",\"metadata\":{\"name\":\"node-" + i + "\"},\"spec\":{\"unschedulable\":true},"
				+ "\"status\":{\"conditions\":[{\"type\":\"Ready\",\"status\":\"True\"}]}}";
		}
		Survey survey = survey(Set.of(), nodes);
		Report report = Health.judge(survey, NOW, HOUR);
		assertEquals(nodes.length, report.at(Level.PROBLEM).size(), "all are counted");
		AMap<AString, ACell> result = Health.render(survey, report);
		assertEquals(Health.MAX_FINDINGS, RT.ensureVector(result.get(KubeFields.PROBLEMS)).count());
		assertEquals(Health.NOTE_MORE_FINDINGS.formatted(Health.MAX_FINDINGS, nodes.length, "problems").strip(),
			result.get(KubeFields.NOTE).toString());
	}

	@Test
	void aHealthyClusterHasNoFindingsAndSaysWhatItChecked() {
		Report r = judge(deployment("web", 1, 1, 1), replicaSet("web-5d8f", "web"), pod("web-5d8f-a", "ReplicaSet", "web-5d8f", READY),
			"{\"kind\":\"Node\",\"metadata\":{\"name\":\"node-1\"},\"status\":{\"conditions\":[{\"type\":\"Ready\",\"status\":\"True\"}]}}");
		assertTrue(r.findings().isEmpty(), r.findings().toString());
		assertEquals(1L, r.checked().get(KubeFields.WORKLOADS));
		assertEquals(1L, r.checked().get(KubeFields.PODS));
		assertEquals(1L, r.checked().get(KubeFields.NODES));
	}

	@Test
	void onlyWhatWasReadIsSaidToBeChecked() {
		Report r = Health.judge(survey(Set.of(Survey.NODES, Survey.JOBS)), NOW, HOUR);
		assertEquals(Set.of(KubeFields.WORKLOADS, KubeFields.PODS, KubeFields.CLAIMS, KubeFields.SERVICES), r.checked().keySet());
	}

	@Test
	void aPodIsFailingOutrightOnlyForAReasonThatDoesNotClearByItself() {
		assertTrue(Readiness.failingOutright(JSON.parse("{\"status\":" + crashLooping() + "}")) != null);
		assertNull(Readiness.failingOutright(JSON.parse("{\"status\":" + starting(60) + "}")));
		assertNull(Readiness.failingOutright(JSON.parse("{\"status\":" + READY + "}")));
		assertFalse(Readiness.STUCK_WAITING.contains("ContainerCreating"));
	}
}
