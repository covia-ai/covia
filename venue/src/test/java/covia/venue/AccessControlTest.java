package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.data.prim.CVMLong;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.grid.Job;
import covia.grid.Status;
import covia.lattice.CapabilityChecker;

public class AccessControlTest {

	// Pure-logic tests of AccessControl.canAccessJob() use these literal
	// DIDs — they don't touch engine state so the shared engine is fine.
	private static final AString ALICE_LITERAL = Strings.create("did:key:z6MkAlice");
	private static final AString BOB_LITERAL = Strings.create("did:key:z6MkBob");

	final Engine engine = TestEngine.ENGINE;

	// Per-test DIDs for tests that submit real jobs to the shared engine.
	// Counting/scoping assertions would break with a shared DID.
	private AString alice;
	private AString bob;

	@BeforeEach
	public void setup(TestInfo info) throws IOException {
		alice = TestEngine.uniqueDID(info.getDisplayName() + "-alice");
		bob = TestEngine.uniqueDID(info.getDisplayName() + "-bob");
	}

	// ========== AccessControl Unit Tests ==========

	@Test
	public void testAccessControlExists() {
		AccessControl ac = engine.getAccessControl();
		assertNotNull(ac, "AccessControl should be initialised");
	}

	@Test
	public void testVenueOwnedJobsAccessibleByVenue() {
		AccessControl ac = engine.getAccessControl();
		// venueContext() identifies the caller as the venue itself.
		RequestContext venueCtx = engine.venueContext();
		// Venue can access jobs whose :caller is the venue's DID
		AMap<AString, ACell> venueJob = Maps.of(
			Fields.STATUS, Status.PENDING,
			Fields.CALLER, engine.getDIDString(),
			Fields.UPDATED, CVMLong.create(1000L));
		assertTrue(ac.canAccessJob(venueCtx, engine.getDIDString(), venueJob));
		// Venue does NOT magically own jobs created by other users —
		// it's just another DID under the new model.
		AMap<AString, ACell> aliceJob = venueJob.assoc(Fields.CALLER, ALICE_LITERAL);
		assertFalse(ac.canAccessJob(venueCtx, ALICE_LITERAL, aliceJob),
			"venue ctx is not a wildcard owner — ownership is per-DID");
	}

	@Test
	public void testOwnerCanAccess() {
		AccessControl ac = engine.getAccessControl();

		AMap<AString, ACell> aliceJob = Maps.of(
			Fields.STATUS, Status.PENDING,
			Fields.CALLER, ALICE_LITERAL,
			Fields.UPDATED, CVMLong.create(1000L));

		assertTrue(ac.canAccessJob(RequestContext.of(ALICE_LITERAL), ALICE_LITERAL, aliceJob),
			"Owner should be able to access their own job");
	}

	@Test
	public void testNonOwnerDenied() {
		AccessControl ac = engine.getAccessControl();

		AMap<AString, ACell> aliceJob = Maps.of(
			Fields.STATUS, Status.PENDING,
			Fields.CALLER, ALICE_LITERAL,
			Fields.UPDATED, CVMLong.create(1000L));

		assertFalse(ac.canAccessJob(RequestContext.of(BOB_LITERAL), ALICE_LITERAL, aliceJob),
			"Non-owner should be denied access");
	}

	@Test
	public void testAnonymousDenied() {
		AccessControl ac = engine.getAccessControl();

		AMap<AString, ACell> aliceJob = Maps.of(
			Fields.STATUS, Status.PENDING,
			Fields.CALLER, ALICE_LITERAL,
			Fields.UPDATED, CVMLong.create(1000L));

		assertFalse(ac.canAccessJob(RequestContext.ANONYMOUS, ALICE_LITERAL, aliceJob),
			"Anonymous should be denied access");
	}

	@Test
	public void testVenueInternalJobDenied() {
		AccessControl ac = engine.getAccessControl();

		// A record kept in no account (venue-internal)
		AMap<AString, ACell> internalJob = Maps.of(
			Fields.STATUS, Status.PENDING,
			Fields.UPDATED, CVMLong.create(1000L));

		assertFalse(ac.canAccessJob(RequestContext.of(ALICE_LITERAL), null, internalJob),
			"a job kept in no account is no one's");
	}

	@Test
	public void testNullJobDataDenied() {
		AccessControl ac = engine.getAccessControl();
		assertFalse(ac.canAccessJob(RequestContext.of(ALICE_LITERAL), ALICE_LITERAL, null));
	}

	@Test
	public void testCreatorAttributionDoesNotGrantJobAuthority() {
		AccessControl ac = engine.getAccessControl();
		// An agent of Alice's under its own caps: a sub-principal in her namespace.
		RequestContext dispatch = RequestContext.ofAgent(ALICE_LITERAL, Strings.create("helper"))
			.withCaps(Vectors.empty());
		assertTrue(dispatch.isSubPrincipal());
		assertEquals(ALICE_LITERAL, dispatch.getUserDID());

		AMap<AString, ACell> launched = Maps.of(
			Fields.ID, Blob.fromHex("00112233445566778899aabbccddeeff"),
			Fields.STATUS, Status.PENDING,
			Fields.CALLER, dispatch.getAuthorityDID(),
			Fields.UPDATED, CVMLong.create(1000L));
		assertFalse(ac.canAccessJob(dispatch, ALICE_LITERAL, launched), "creating a Job grants no continuing access");
		assertFalse(ac.canAccessJob(dispatch, ALICE_LITERAL, launched, Abilities.JOB_MANAGE));
		AMap<AString, ACell> alicesOwn = launched.dissoc(Fields.CALLER);
		assertFalse(ac.canAccessJob(dispatch, ALICE_LITERAL, alicesOwn),
			"sharing Alice's namespace is proximity, not permission");
		assertFalse(ac.canAccessJob(dispatch, ALICE_LITERAL, alicesOwn, Capability.CRUD_WRITE));
		assertTrue(ac.canAccessJob(RequestContext.of(ALICE_LITERAL), ALICE_LITERAL, launched), "the owner reaches both");
	}

	// ========== RequestContext Properties ==========

	@Test
	public void testRequestContextProperties() {
		assertFalse(RequestContext.ANONYMOUS.isAuthenticated());
		assertTrue(RequestContext.ANONYMOUS.isAnonymous());

		RequestContext authed = RequestContext.of(ALICE_LITERAL);
		assertTrue(authed.isAuthenticated());
		assertFalse(authed.isAnonymous());

		// Venue context is just a DID-bound ctx like any other — the
		// venue's own DID is the caller.
		RequestContext venueCtx = engine.venueContext();
		assertTrue(venueCtx.isAuthenticated());
		assertFalse(venueCtx.isAnonymous());
		assertEquals(engine.getDIDString(), venueCtx.getAuthorityDID());

		assertSame(RequestContext.ANONYMOUS, RequestContext.of(null));
	}

	// ========== Engine Integration: Invoke with Context ==========

	@Test
	public void testInvokeWithRequestContext() {
		RequestContext aliceCtx = RequestContext.of(alice);
		Job job = engine.jobs().invokeOperation(
			"v/test/ops/echo", Maps.of("message", "hello"), aliceCtx);
		assertNotNull(job, "Should be able to invoke with authenticated context");

		// The caller is the account the job is kept in, so the record leaves it out
		assertNull(job.getData().get(Fields.CALLER), "a caller that is the account is left out");
		assertEquals(alice, job.getCaller(), "and read as that account");
		assertEquals(alice, engine.jobs().getJobData(job.getID(), aliceCtx).get(Fields.CALLER),
			"a job's status, handed out on its own, names it in full");
	}

	@Test
	public void testInvokeWithNullCallerThrows() {
		// callerDID is required — null should throw AuthException
		assertThrows(AuthException.class,
			() -> engine.jobs().invokeOperation(
				"v/test/ops/echo", Maps.of("message", "hello"), RequestContext.ANONYMOUS));
	}

	// ========== Engine Integration: Job Scoping ==========

	@Test
	public void testGetJobsScopedByCaller() {
		RequestContext aliceCtx = RequestContext.of(alice);
		RequestContext bobCtx = RequestContext.of(bob);

		// Alice creates a job
		Job aliceJob = engine.jobs().invokeOperation(
			"v/test/ops/echo", Maps.of("message", "alice"), aliceCtx);
		// Bob creates a job
		Job bobJob = engine.jobs().invokeOperation(
			"v/test/ops/echo", Maps.of("message", "bob"), bobCtx);

		// Per-test DIDs — the only jobs under these DIDs are the ones we
		// just submitted, so an exact count is safe on the shared engine.
		var aliceJobs = engine.jobs().getJobs(aliceCtx);
		assertEquals(1, aliceJobs.count(), "Alice should see only her own job");
		assertNotNull(aliceJobs.get(aliceJob.getID()));

		var bobJobs = engine.jobs().getJobs(bobCtx);
		assertEquals(1, bobJobs.count(), "Bob should see only his own job");
		assertNotNull(bobJobs.get(bobJob.getID()));
	}

	@Test
	public void testListingJobsNeedsReadOnTheJobs() {
		RequestContext aliceCtx = RequestContext.of(alice);
		Job job = engine.jobs().invokeOperation("v/test/ops/echo", Maps.of("message", "listed"), aliceCtx);
		RequestContext invokeOnly = aliceCtx.withCaps(Vectors.of(
			Capability.create(Strings.create(""), Strings.create("invoke"))));
		assertThrows(AuthException.class, () -> engine.jobs().getJobs(invokeOnly),
			"a caller who may not read its jobs may not list them");
		assertThrows(AuthException.class, () -> engine.jobs().countJobs(invokeOnly));

		RequestContext readsJobs = aliceCtx.withCaps(Vectors.of(
			Capability.create(Strings.create("j/"), Abilities.JOB_READ)));
		assertNotNull(engine.jobs().getJobs(readsJobs).get(job.getID()));
		assertEquals(1, engine.jobs().countJobs(readsJobs));
	}

	@Test
	public void testInternalSeesVenueJobs() {
		// Internal requests see the venue's own DID jobs
		Job venueJob = engine.jobs().invokeOperation(
			"v/test/ops/echo", Maps.of("message", "venue-internal"), engine.venueContext());

		var venueJobs = engine.jobs().getJobs(engine.venueContext());
		assertNotNull(venueJobs.get(venueJob.getID()),
			"Internal should see venue's own jobs");
	}

	@Test
	public void testGetJobDataDeniedForNonOwner() {
		RequestContext aliceCtx = RequestContext.of(alice);
		RequestContext bobCtx = RequestContext.of(bob);

		// Use a non-completing job so it stays in activeJobs for access control check
		Job aliceJob = engine.jobs().invokeOperation(
			"v/test/ops/never", Maps.of("message", "hello"), aliceCtx);

		// Alice can see her job
		assertNotNull(engine.jobs().getJobData(aliceJob.getID(), aliceCtx));

		// Bob cannot
		assertThrows(AuthException.class,
			() -> engine.jobs().getJobData(aliceJob.getID(), bobCtx),
			"Non-owner should get AuthException");

		// Clean up
		engine.jobs().cancelJob(aliceJob.getID(), aliceCtx);
	}

	@Test
	public void testCancelJobDeniedForNonOwner() {
		RequestContext aliceCtx = RequestContext.of(alice);
		RequestContext bobCtx = RequestContext.of(bob);

		Job aliceJob = engine.jobs().invokeOperation(
			"v/test/ops/never", Maps.empty(), aliceCtx);

		// Bob cannot cancel Alice's job
		assertThrows(AuthException.class,
			() -> engine.jobs().cancelJob(aliceJob.getID(), bobCtx));

		// Alice can cancel her own job
		assertNotNull(engine.jobs().cancelJob(aliceJob.getID(), aliceCtx));
	}

	@Test
	public void testVenueJobInvisibleToExternalUser() {
		// Create a job with the venue's own DID (internal/programmatic)
		Job venueJob = engine.jobs().invokeOperation(
			"v/test/ops/echo", Maps.of("message", "internal"), engine.venueContext());

		RequestContext aliceCtx = RequestContext.of(alice);

		// Alice cannot see the venue's job in her job list
		var aliceJobs = engine.jobs().getJobs(aliceCtx);
		assertNull(aliceJobs.get(venueJob.getID()),
			"Venue jobs should not be visible to external callers");

		// Internal sees venue's own jobs
		var internalJobs = engine.jobs().getJobs(engine.venueContext());
		assertNotNull(internalJobs.get(venueJob.getID()),
			"Internal should see venue's own jobs");
	}

	@Test
	public void testPublicScopeBoundsSharedAnonymousJobs() {
		// Every anonymous caller is the one public principal, so its jobs are
		// shared: the operator's public scope decides what any of them may do.
		AString pub = engine.publicPrincipal();
		Job job = engine.jobs().invokeOperation("v/test/ops/never", Maps.of(Fields.MESSAGE, "anon-a"),
			RequestContext.of(pub));
		RequestContext readOnly = RequestContext.of(pub).withCaps(CapabilityChecker.readOnlyScope(pub));
		try {
			assertNotNull(engine.jobs().getJobData(job.getID(), readOnly), "whoever names an anonymous caller's job reads it");
			assertThrows(AuthException.class, () -> engine.jobs().getJobs(readOnly), "listing the jobs needs job/read");
			RequestContext lists = readOnly.withCaps(readOnly.getCaps().conj(Maps.of("with", "j/", "can", Abilities.JOB_READ)));
			assertNotNull(engine.jobs().getJobs(lists).get(job.getID()));
			assertNotNull(RT.getIn(engine.resolvePath(Strings.create("j"), lists), job.getID()), "job/read lists them as data too");
			assertThrows(AuthException.class, () -> engine.resolvePath(Strings.create("j"), readOnly));
			assertThrows(AuthException.class, () -> engine.jobs().cancelJob(job.getID(), readOnly),
				"a read-only public caller must not cancel another anonymous caller's job");
		} finally {
			job.cancel();
		}
	}

	@Test
	public void testScopeBoundsAccessToTheUsersOwnJobs() {
		// Only an unscoped context is the owner outright; a scope counts here as
		// at every other check.
		Job job = engine.jobs().invokeOperation("v/test/ops/never", Maps.of(Fields.MESSAGE, "alice"),
			RequestContext.of(alice));
		RequestContext narrowed = RequestContext.of(alice).withCaps(Vectors.of(
			Maps.of("with", Strings.create("g/Helper"), "can", Abilities.AGENT_REQUEST)));
		try {
			assertThrows(AuthException.class, () -> engine.jobs().getJobData(job.getID(), narrowed));
			assertThrows(AuthException.class, () -> engine.jobs().cancelJob(job.getID(), narrowed));
		} finally {
			job.cancel();
		}
	}
}
