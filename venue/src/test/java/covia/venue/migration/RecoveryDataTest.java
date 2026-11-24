package covia.venue.migration;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.grid.Status;
import covia.lattice.Covia;
import covia.lattice.Namespace;
import covia.venue.JobIndex;

/** Venue step 4 → 5 ({@link RecoveryData}) as a function of the venue value. */
class RecoveryDataTest {
	private static final AString ALICE = Strings.create("did:test:alice");
	private static final MigrationStep STEP = new RecoveryData();

	private static final Blob MIRROR = Blob.fromHex("01".repeat(16));
	private static final Blob CALL = Blob.fromHex("a1".repeat(16));
	private static final Blob ASKED = Blob.fromHex("02".repeat(16));
	private static final Blob SESSION = Blob.fromHex("03".repeat(16));
	private static final Blob RUN = Blob.fromHex("04".repeat(16));
	private static final Blob DONE = Blob.fromHex("05".repeat(16));
	private static final Blob OTHER = Blob.fromHex("06".repeat(16));
	private static final Blob FLOW = Blob.fromHex("07".repeat(16));

	private static final AMap<AString, ACell> FOLLOWING = Maps.of("protocol", "covia-agent", "target", "https://peer.test");

	private static AMap<AString, ACell> job(Blob id, AString status, String adapter) {
		return Maps.of(Fields.ID, id, Fields.STATUS, status, Fields.ADAPTER, adapter);
	}

	/**
	 * A version 4 venue value: a mirror, a request to another venue's agent,
	 * a Claude Code session and a one-shot run, all unfinished with entries; a
	 * finished mirror; another adapter's job that uses the same field names;
	 * and an orchestration showing its children's records.
	 */
	private static ACell legacy() {
		AMap<AString, ACell> asked = job(ASKED, Status.STARTED, "remoteagent").assoc(RecoveryData.REMOTE_AGENT, Strings.create("helper"));
		AMap<AString, ACell> run = job(RUN, Status.STARTED, "claudecode").assoc(RecoveryData.PROJECT, Strings.create("alpha"));
		Index<Blob, ACell> jobs = Index.<Blob, ACell>none()
			.assoc(MIRROR, job(MIRROR, Status.STARTED, "test").assoc(RecoveryData.MIRROR_OF, CALL))
			.assoc(ASKED, asked)
			.assoc(SESSION, job(SESSION, Status.INPUT_REQUIRED, "claudecode").assoc(RecoveryData.PROJECT, Strings.create("alpha"))
				.assoc(RecoveryData.KIND, RecoveryData.SESSION).assoc(Strings.create("session"), Strings.create("s-1")))
			.assoc(RUN, run)
			.assoc(DONE, job(DONE, Status.COMPLETE, "test").assoc(RecoveryData.MIRROR_OF, CALL))
			.assoc(OTHER, job(OTHER, Status.STARTED, "test").assoc(RecoveryData.PROJECT, Strings.create("theirs"))
				.assoc(RecoveryData.KIND, RecoveryData.SESSION))
			.assoc(FLOW, job(FLOW, Status.COMPLETE, "orchestrator").assoc(Fields.STEPS, Vectors.of(asked, null, run)));
		Index<Blob, ACell> entries = Index.<Blob, ACell>none()
			.assoc(MIRROR, Maps.of(JobIndex.OWNER, ALICE))
			.assoc(ASKED, Maps.of(JobIndex.OWNER, ALICE, JobIndex.ADAPTER_DATA, FOLLOWING))
			.assoc(SESSION, Maps.of(JobIndex.OWNER, ALICE))
			.assoc(RUN, Maps.of(JobIndex.OWNER, ALICE))
			.assoc(OTHER, Maps.of(JobIndex.OWNER, ALICE));
		return Index.<Keyword, ACell>none()
			.assoc(Covia.USER_DATA, Maps.of(ALICE, Maps.of(Namespace.J, jobs)))
			.assoc(Covia.JOBS, entries);
	}

	private static AMap<AString, ACell> record(ACell venue, Blob id) {
		return RT.ensureMap(RT.getIn(venue, Covia.USER_DATA, ALICE, Namespace.J, id));
	}

	private static AMap<AString, ACell> entry(ACell venue, Blob id) {
		return RT.ensureMap(RT.getIn(venue, Covia.JOBS, id));
	}

	@Test void aRecordKeepsNothingThatWasOnlyForItsRecovery() {
		ACell venue = STEP.apply(legacy());
		assertEquals(job(MIRROR, Status.STARTED, "test"), record(venue, MIRROR));
		assertEquals(job(DONE, Status.COMPLETE, "test"), record(venue, DONE), "a finished job's record too");
		assertEquals(job(ASKED, Status.STARTED, "remoteagent"), record(venue, ASKED));
		assertEquals(job(SESSION, Status.INPUT_REQUIRED, "claudecode").assoc(Strings.create("session"), Strings.create("s-1")),
			record(venue, SESSION), "the session a job continues is its caller's to read, and stays");
		assertEquals(job(RUN, Status.STARTED, "claudecode"), record(venue, RUN));
		assertEquals(Vectors.of(job(ASKED, Status.STARTED, "remoteagent"), null, job(RUN, Status.STARTED, "claudecode")),
			record(venue, FLOW).get(Fields.STEPS), "nor do the copies an orchestration shows of its children");
	}

	@Test void anUnfinishedJobsEntryTakesWhatRecoversIt() {
		ACell venue = STEP.apply(legacy());
		assertEquals(Maps.of(JobIndex.OWNER, ALICE, JobIndex.MIRROR_OF, CALL), entry(venue, MIRROR), "a mirror's entry names its call");
		assertEquals(Maps.of(JobIndex.OWNER, ALICE, JobIndex.ADAPTER_DATA, FOLLOWING.assoc(RecoveryData.REMOTE_AGENT, Strings.create("helper"))),
			entry(venue, ASKED), "the agent asked joins how the venue follows the request");
		assertEquals(Maps.of(JobIndex.OWNER, ALICE, JobIndex.ADAPTER_DATA,
				Maps.of(RecoveryData.KIND, RecoveryData.SESSION, RecoveryData.PROJECT, "alpha")),
			entry(venue, SESSION), "a session's adapter keeps that it is one, and its project");
		assertEquals(Maps.of(JobIndex.OWNER, ALICE), entry(venue, RUN), "a one-shot run is not restored, so keeps nothing");
		assertNull(entry(venue, DONE), "a finished job has no entry");
	}

	@Test void scratchLeavesTheRecordForTheEntryOfAnUnfinishedJob() {
		Blob working = Blob.fromHex("08".repeat(16));
		Blob ended = Blob.fromHex("09".repeat(16));
		AMap<AString, ACell> notes = Maps.of("draft", "working");
		AMap<AString, ACell> open = job(working, Status.STARTED, "test").assoc(RecoveryData.TEMP, notes);
		Index<Blob, ACell> jobs = Index.<Blob, ACell>none()
			.assoc(working, open)
			.assoc(ended, job(ended, Status.COMPLETE, "orchestrator").assoc(RecoveryData.TEMP, notes).assoc(Fields.STEPS, Vectors.of(open)));
		ACell venue = STEP.apply(Index.<Keyword, ACell>none()
			.assoc(Covia.USER_DATA, Maps.of(ALICE, Maps.of(Namespace.J, jobs)))
			.assoc(Covia.JOBS, Index.<Blob, ACell>none().assoc(working, Maps.of(JobIndex.OWNER, ALICE))));

		assertEquals(job(working, Status.STARTED, "test"), record(venue, working));
		assertEquals(Maps.of(JobIndex.OWNER, ALICE, JobIndex.SCRATCH, notes), entry(venue, working),
			"an unfinished job keeps its scratch, in its entry");
		assertEquals(job(ended, Status.COMPLETE, "orchestrator").assoc(Fields.STEPS, Vectors.of(job(working, Status.STARTED, "test"))),
			record(venue, ended), "a finished job's scratch ended with it, and the copies of its children show none");
		assertNull(entry(venue, ended));
		assertSame(venue, STEP.apply(venue));
	}

	@Test void anotherAdaptersFieldsOfTheSameNamesStay() {
		ACell before = legacy();
		ACell venue = STEP.apply(before);
		assertSame(record(before, OTHER), record(venue, OTHER));
		assertSame(entry(before, OTHER), entry(venue, OTHER));
	}

	@Test void aCurrentVenueComesBackAsTheSameCell() {
		ACell venue = STEP.apply(legacy());
		assertSame(venue, STEP.apply(venue));
		ACell empty = Index.<Keyword, ACell>none();
		assertSame(empty, STEP.apply(empty));
	}
}
