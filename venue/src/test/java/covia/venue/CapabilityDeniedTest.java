package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import convex.auth.ucan.Capability;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.CapabilityDeniedException;
import covia.exception.JobFailedException;
import covia.exception.RuleRefusedException;
import covia.grid.Job;

/**
 * A capability denial carries, as typed values, the capability the request
 * lacked and the authority that was refused.
 */
class CapabilityDeniedTest {

	private static final Engine engine = TestEngine.ENGINE;
	private static final AString READ = Capability.CRUD_READ;
	private static final AString WRITE = Capability.CRUD_WRITE;

	private static AString path(String path) {
		return Strings.create(path);
	}

	/** {@code did}, able only to read under {@code with}. */
	private static RequestContext reading(AString did, String with) {
		return RequestContext.of(did).withCaps(Vectors.of(Capability.create(path(with), READ)));
	}

	private static void assertDenied(AString resource, AString ability, AString authority, Executable check) {
		CapabilityDeniedException denied = assertThrows(CapabilityDeniedException.class, check);
		assertEquals(resource, denied.getResource());
		assertEquals(ability, denied.getAbility());
		assertEquals(authority, denied.getAuthority());
	}

	@Test void aBarePathIsReportedAsItResolves() {
		AString alice = TestEngine.uniqueDID("DeniedScope");
		RequestContext ctx = reading(alice, "w/shared/");
		assertDenied(path(alice + "/w/private"), WRITE, alice,
			() -> engine.requireAuthority(ctx, path("w/private"), WRITE));
	}

	@Test void anotherUsersResourceIsDeniedAlike() {
		AString alice = TestEngine.uniqueDID("DeniedAlice");
		AString bob = TestEngine.uniqueDID("DeniedBob");
		engine.getVenueState().users().ensure(bob);
		AString bobs = path(bob + "/w/x");
		assertDenied(bobs, READ, alice,
			() -> engine.requireAuthority(RequestContext.of(alice), bobs, READ));
	}

	/** An agent whose controller is in another account acts with that controller's authority, which is what is refused. */
	@Test void anAgentsControllerElsewhereIsTheOneRefused() {
		AString alice = TestEngine.uniqueDID("DeniedOwner");
		AString bob = TestEngine.uniqueDID("DeniedController");
		engine.getVenueState().users().ensure(bob);
		AString helper = Strings.intern("helper");
		engine.getVenueState().users().ensure(alice).agents().create(helper, null, null, null, bob);
		RequestContext ctx = engine.context(alice, covia.grid.Principals.agentDID(alice, helper));
		assertDenied(path(alice + "/w/notes"), READ, bob,
			() -> engine.requireAuthority(ctx, path("w/notes"), READ));
	}

	/** A job refused what it needs says so in its code and info, as well as in words. */
	@Test void aRefusedJobCarriesACodeAndWhatItLacked() {
		AString alice = TestEngine.uniqueDID("DeniedJob");
		RequestContext ctx = RequestContext.of(alice).withCaps(Vectors.of(
			Capability.create(path("w/shared/"), READ), Capability.create(path("v/ops/"), Abilities.INVOKE)));
		Job job = engine.jobs().invokeOperation("v/ops/covia/read", Maps.of(Fields.PATH, "w/private"), ctx);
		assertThrows(JobFailedException.class, () -> job.awaitResult(5000));
		assertEquals(CapabilityDeniedException.CODE, job.getErrorCode());
		assertEquals(Maps.of(Fields.RESOURCE, alice + "/w/private", Fields.ABILITY, READ), job.getInfo());

		assertEquals(Maps.empty(), new CapabilityDeniedException("no", null, null, null).failureInfo());
		RuleRefusedException rule = new RuleRefusedException("no", path("w/x"), READ, alice);
		assertEquals(RuleRefusedException.CODE, rule.failureCode());
		assertEquals(Maps.of(Fields.RESOURCE, "w/x", Fields.ABILITY, READ), rule.failureInfo());
		CapabilityDeniedException reworded = rule.withMessage("not here");
		assertEquals("not here", reworded.getMessage());
		assertEquals(rule.failureCode(), reworded.failureCode(), "still a rule's refusal, which no grant lifts");
		assertEquals(rule.failureInfo(), reworded.failureInfo());
	}

	@Test void invokingAnOperationNamesTheOperation() {
		AString alice = TestEngine.uniqueDID("DeniedInvoke");
		RequestContext ctx = reading(alice, "w/shared/");
		assertDenied(path("v/test/ops/echo"), Abilities.INVOKE, alice,
			() -> engine.requireInvoke(ctx, path("v/test/ops/echo")));
	}

	@Test void theContextsOwnChecksCarryItToo() {
		AString alice = TestEngine.uniqueDID("DeniedContext");
		assertDenied(path(alice + "/w/private"), WRITE, alice,
			() -> reading(alice, "w/shared/").requireCapability(path("w/private"), WRITE));
		assertDenied(path(alice + "/w/x"), WRITE, alice,
			() -> RequestContext.of(alice).requireExplicitCapability(path("w/x"), WRITE));
	}

	@Test void aRequestWithNoContextNamesNoAuthority() {
		CapabilityDeniedException denied = assertThrows(CapabilityDeniedException.class,
			() -> engine.requireAuthority(null, path("w/x"), READ));
		assertEquals(path("w/x"), denied.getResource());
		assertNull(denied.getAuthority());
	}
}
