package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.auth.ucan.UCAN;
import convex.auth.ucan.Capability;
import convex.auth.ucan.RootAuthorityPolicy;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.lattice.Covia;
import covia.lattice.CoviaPath;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestAgents;
import covia.venue.TestEngine;
import covia.venue.User;

class UserAdapterTest {

	private static final Engine engine = TestEngine.ENGINE;

	@Test
	void adapterAndOperationsAreInstalled() {
		assertInstanceOf(UserAdapter.class, engine.getAdapter("user"));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/create"), engine.venueContext()));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/sudo"), engine.venueContext()));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/info"), engine.venueContext()));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/list"), engine.venueContext()));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/authentication-add"), engine.venueContext()));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/authentication-revoke"), engine.venueContext()));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/authentication-list"), engine.venueContext()));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/update-config"), engine.venueContext()));
		assertNotNull(engine.resolvePath(Strings.create("v/ops/user/set-config"), engine.venueContext()));
	}

	@Test
	void createsArbitrarySelfSovereignDIDIdempotently() throws Exception {
		AString did = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		ACell first = create(Maps.of(Fields.DID, did));
		assertEquals(did, RT.getIn(first, Fields.DID));
		assertEquals(CVMBool.TRUE, RT.getIn(first, Fields.CREATED));
		assertNotNull(engine.getVenueState().users().user(did));

		ACell second = create(Maps.of(Fields.DID, did));
		assertEquals(CVMBool.FALSE, RT.getIn(second, Fields.CREATED));
	}

	@Test
	void createsExplicitDidWebAndVenueManagedUsername() throws Exception {
		AString external = Strings.create("did:web:identity.example:u:bob");
		assertEquals(external, RT.getIn(create(Maps.of(Fields.DID, external)), Fields.DID));

		ACell managed = create(Maps.of("username", "alice"));
		AString expected = Strings.create("did:web:" + TestEngine.HOSTNAME + ":u:alice");
		assertEquals(expected, RT.getIn(managed, Fields.DID));
		assertNotNull(engine.getVenueState().users().user(expected));
		assertEquals(expected,
			engine.getAuth().getUser(Strings.create("alice")).get(Fields.DID));
	}

	@Test
	void conflictingInitialKeyLeavesNoAccountOrDirectoryEntry() throws Exception {
		AString key = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		create(Maps.of("username", TestEngine.uniqueName("key-owner"), Fields.AUTHENTICATION_KEYS, Vectors.of(key)));
		AString name = Strings.create(TestEngine.uniqueName("key-contender"));
		AString did = engine.managedUserDID(name);
		ExecutionException refusal = assertThrows(ExecutionException.class, () ->
			create(Maps.of("username", name, Fields.AUTHENTICATION_KEYS, Vectors.of(key))));
		assertInstanceOf(ConflictException.class, refusal.getCause());
		assertNull(engine.getVenueState().users().user(did));
		assertNull(engine.getAuth().getUser(name));

		AString fresh = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		AMap<AString, ACell> retry = Maps.of("username", name, Fields.AUTHENTICATION_KEYS, Vectors.of(fresh));
		assertEquals(CVMBool.TRUE, RT.getIn(create(retry), Fields.CREATED));
		assertEquals(CVMBool.FALSE, RT.getIn(create(retry), Fields.CREATED));
		assertTrue(engine.getAuth().isAuthenticationKeyActive(name, fresh));
	}

	@Test
	void managedAccountCreationDoesNotMintAUserIdentityKey() throws Exception {
		ACell created = create(Maps.of("username", "no-user-key"));
		AString did = RT.ensureString(RT.getIn(created, Fields.DID));
		User user = engine.getVenueState().users().user(did);

		assertNotNull(user);
		assertEquals(Maps.empty(), user.get(),
			"account provisioning should create only an empty user-state record");
		assertTrue(user.secrets().list().isEmpty(),
			"creating a custodial account must not mint or store a per-user identity key");
	}

	@Test
	void venueIsRootForWhatItHosts() {
		RootAuthorityPolicy policy = engine.rootAuthorityPolicy();
		AString venue = engine.getDIDString();
		AString managed = Strings.create("did:web:" + TestEngine.HOSTNAME + ":u:alice");
		AString self = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		// The venue hosts this identity by the end of the test, so no other run may reuse it
		AString external = Strings.create("did:web:identity.example:u:" + AKeyPair.generate().getAccountKey().toHexString());

		assertTrue(policy.acceptsRoot(venue, Strings.create(managed + "/w/notes")));
		assertTrue(policy.acceptsRoot(venue, Strings.create(managed + ":admin/w/notes")),
			"everything below the managed namespace is the venue's");
		assertTrue(policy.acceptsRoot(venue, Strings.create(managed + ":g:helper/x/crypto/keys/")),
			"a hosted user's agent is hosted too");
		assertFalse(policy.acceptsRoot(venue,
			Strings.create("did:web:" + TestEngine.HOSTNAME + ".evil:u:alice/w/notes")),
			"a hostname-prefix lookalike must not enter the managed namespace");

		assertFalse(policy.acceptsRoot(venue, Strings.create(self + "/w/notes")),
			"an identity the venue does not host is not the venue's");
		assertFalse(policy.acceptsRoot(venue, Strings.create(external + "/w/notes")));
		assertFalse(policy.acceptsRoot(venue, Strings.create(self + ":g:helper/w/notes")),
			"nor is an agent of one");
		engine.getVenueState().users().ensure(self);
		engine.getVenueState().users().ensure(external);
		assertTrue(policy.acceptsRoot(venue, Strings.create(self + "/w/notes")),
			"a self-sovereign identity the venue hosts is the venue's, here");
		assertTrue(policy.acceptsRoot(venue, Strings.create(self + ":g:helper/w/notes")));
		assertTrue(policy.acceptsRoot(venue, Strings.create(external + "/w/notes")));
	}

	@Test
	void identityIsRootForWhatItSignsInAs() {
		RootAuthorityPolicy policy = engine.rootAuthorityPolicy();
		AString self = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		AString other = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		AString web = Strings.create("did:web:identity.example:u:carol");

		assertTrue(policy.acceptsRoot(self, Strings.create(self + "/w/notes")));
		assertTrue(policy.acceptsRoot(self, Strings.create(self + ":g:helper/x/crypto/keys/")),
			"a did:key signs in as its agents, so it roots their grants");
		assertTrue(policy.acceptsRoot(self, Strings.create(self + ":u:bob:dev/w/notes")),
			"and as every identity nested below it, at any depth");
		assertFalse(policy.acceptsRoot(self, Strings.create(other + "/w/notes")));
		assertFalse(policy.acceptsRoot(self, Strings.create(self + "x/w/notes")),
			"a DID that only starts with the same text is not nested");
		assertFalse(policy.acceptsRoot(web, Strings.create(web + ":g:helper/w/notes")),
			"a did:web signs in as nothing below it");
		assertFalse(policy.acceptsRoot(Strings.create(self + ":g:helper"), Strings.create(self + ":g:helper:x/w/notes")),
			"only a bare did:key signs in as a nested identity");
	}

	@Test
	void didKeyVenueIsRootForIdentitiesNestedBelowIt() {
		Engine didKeyVenue = engine;
		RootAuthorityPolicy policy = didKeyVenue.rootAuthorityPolicy();
		AString venue = didKeyVenue.getDIDString();
		AString issued = Strings.create(venue + ":u:alice");
		AString external = Strings.create(
			UCAN.toDIDKey(AKeyPair.generate().getAccountKey()) + ":u:alice");

		assertTrue(policy.acceptsRoot(venue, Strings.create(issued + "/w/notes")));
		assertTrue(policy.acceptsRoot(venue, Strings.create(issued + ":admin/w/notes")));
		assertFalse(policy.acceptsRoot(venue, Strings.create(external + "/w/notes")),
			"another did:key's nested identity is not the venue's");
	}

	@Test
	void rejectsMalformedDIDAndAmbiguousIdentityInput() {
		ExecutionException badDID = assertThrows(ExecutionException.class,
			() -> create(Maps.of(Fields.DID, "alice")));
		assertInstanceOf(InvalidInputException.class, badDID.getCause());

		ExecutionException both = assertThrows(ExecutionException.class,
			() -> create(Maps.of(Fields.DID, "did:example:alice", "username", "alice")));
		assertInstanceOf(InvalidInputException.class, both.getCause());

		ExecutionException badUsername = assertThrows(ExecutionException.class,
			() -> create(Maps.of("username", "alice/admin")));
		assertInstanceOf(InvalidInputException.class, badUsername.getCause());
	}

	@Test
	void ordinaryRegisteredUserCannotProvisionAnotherUser() throws Exception {
		AString caller = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		engine.getVenueState().users().create(caller);
		AString target = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());

		ExecutionException denied = assertThrows(ExecutionException.class,
			() -> engine.jobs().invokeInternal("v/ops/user/create",
				Maps.of(Fields.DID, target), RequestContext.of(caller))
				.get(5, TimeUnit.SECONDS));
		assertInstanceOf(AuthException.class, denied.getCause());
		assertFalse(denied.getCause().getMessage().isBlank());
		assertEquals(null, engine.getVenueState().users().user(target));
	}

	@Test
	void userCanReadSelfAndVenueCanList() throws Exception {
		AString did = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		create(Maps.of(Fields.DID, did));

		ACell info = engine.jobs().invokeInternal("v/ops/user/info", Maps.empty(),
			RequestContext.of(did)).get(5, TimeUnit.SECONDS);
		assertEquals(did, RT.getIn(info, Fields.DID));
		assertEquals(CVMBool.TRUE, RT.getIn(info, "registered"));

		ACell list = engine.jobs().invokeInternal("v/ops/user/list", Maps.empty(),
			engine.venueContext()).get(5, TimeUnit.SECONDS);
		assertTrue(RT.ensureLong(RT.getIn(list, "total")).longValue() >= 2);
	}

	/** A user's entry reports what their workspace, their agents' workspaces and their drives take up. */
	@Test
	void infoReportsStorageOfWorkspaceAndDrives() throws Exception {
		AString did = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		create(Maps.of(Fields.DID, did));
		RequestContext self = RequestContext.of(did);
		assertEquals(0, stored(self, "drives"), "a user with no drives stores none");

		User user = engine.getVenueState().users().user(did);
		long empty = stored(self, "workspace");
		user.workspace().write(CoviaPath.parse("notes"), Strings.create("w".repeat(10_000)));
		long withNotes = stored(self, "workspace");
		assertTrue(withNotes >= empty + 10_000, "the workspace counts: " + withNotes);

		TestAgents.ensure(user, "storage-agent", null, null);
		user.agent("storage-agent").workspace().write(CoviaPath.parse("notes"), Strings.create("n".repeat(10_000)));
		assertTrue(stored(self, "workspace") >= withNotes + 10_000, "an agent's workspace counts");

		engine.jobs().invokeInternal("v/ops/dlfs/create-drive", Maps.of("drive", "docs"), self).get(5, TimeUnit.SECONDS);
		engine.jobs().invokeInternal("v/ops/dlfs/write",
			Maps.of("drive", "docs", "path", "big.txt", "content", "d".repeat(10_000)), self).get(5, TimeUnit.SECONDS);
		assertTrue(stored(self, "drives") >= 10_000, "a drive's files count");
		engine.jobs().invokeInternal("v/ops/dlfs/delete-drive", Maps.of("drive", "docs"), self).get(5, TimeUnit.SECONDS);
		long deleted = stored(self, "drives");
		assertTrue(deleted > 0 && deleted < 10_000, "a deleted drive leaves only its marker: " + deleted);

		// The operator's listing reports the same figures
		UserAdapter adapter = (UserAdapter) engine.getAdapter("user");
		AVector<ACell> users = RT.ensureVector(RT.getIn(adapter.list(engine.venueContext()), "users"));
		ACell listed = null;
		for (long i = 0; i < users.count(); i++) {
			if (did.equals(RT.getIn(users.get(i), Fields.DID))) listed = users.get(i);
		}
		assertEquals(RT.getIn(adapter.info(self, Maps.empty()), "storage"), RT.getIn(listed, "storage"));
	}

	private static long stored(RequestContext ctx, String figure) {
		UserAdapter adapter = (UserAdapter) engine.getAdapter("user");
		return RT.ensureLong(RT.getIn(adapter.info(ctx, Maps.empty()), "storage", figure)).longValue();
	}

	/** #524: stats.users is the registered population, external DIDs included —
	 *  not just the venue-managed named accounts. */
	@Test
	void statsCountExternalUsers() throws Exception {
		long before = RT.ensureLong(engine.getStats().get(Strings.create("users"))).longValue();
		create(Maps.of(Fields.DID, UCAN.toDIDKey(AKeyPair.generate().getAccountKey())));
		long after = RT.ensureLong(engine.getStats().get(Strings.create("users"))).longValue();
		assertTrue(after > before, "registering an external DID raises stats.users");
	}

	@Test
	void widenedMethodsMatchOperationFormAndReportManagedFlag() throws Exception {
		// #255: CoviaAPI's job-free REST routes call list()/info()/
		// authenticationList() directly (bypassing invokeFuture's op dispatch),
		// so they must enforce identical authority and return identical shapes
		// as the v/ops/user/* operation form.
		UserAdapter adapter = (UserAdapter) engine.getAdapter("user");

		AString selfSovereign = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		create(Maps.of(Fields.DID, selfSovereign));
		ACell managedCreate = create(Maps.of("username", "managed-flag-check"));
		AString managedDid = RT.ensureString(RT.getIn(managedCreate, Fields.DID));

		ACell selfInfo = adapter.info(RequestContext.of(selfSovereign), Maps.empty());
		assertEquals(CVMBool.FALSE, RT.getIn(selfInfo, Fields.MANAGED),
			"a plain self-sovereign DID is not a managed account");

		ACell managedInfo = adapter.info(engine.venueContext(), Maps.of(Fields.DID, managedDid));
		assertEquals(CVMBool.TRUE, RT.getIn(managedInfo, Fields.MANAGED),
			"a venue-managed username account reports managed:true");

		// The venue's activity times are bookkeeping for operators, not the user's data.
		engine.getVenueState().users().user(selfSovereign).workspace().write(CoviaPath.parse("seen"), CVMBool.TRUE);
		assertNull(RT.getIn(adapter.info(RequestContext.of(selfSovereign), Maps.empty()), Covia.K_META),
			"a user does not see the venue's bookkeeping");
		assertNotNull(RT.getIn(adapter.info(engine.venueContext(), Maps.of(Fields.DID, selfSovereign)), Covia.K_META),
			"an operator does");

		// Non-operator, non-self access is denied identically to the op form.
		assertThrows(AuthException.class,
			() -> adapter.info(RequestContext.of(selfSovereign), Maps.of(Fields.DID, managedDid)));
		assertThrows(AuthException.class, () -> adapter.list(RequestContext.of(selfSovereign)));

		ACell list = adapter.list(engine.venueContext());
		assertTrue(RT.ensureLong(RT.getIn(list, "total")).longValue() >= 2);

		ACell auths = adapter.authenticationList(RequestContext.of(managedDid), Maps.empty());
		assertEquals(managedDid, RT.getIn(auths, Fields.DID));

		// #524: a registered external DID has no venue-held authenticators — an
		// empty set for itself and for the operator, never an error; authority
		// and registration are still enforced.
		ACell externalAuths = adapter.authenticationList(engine.venueContext(),
			Maps.of(Fields.DID, selfSovereign));
		assertEquals(selfSovereign, RT.getIn(externalAuths, Fields.DID));
		assertEquals(Maps.empty(), RT.getIn(externalAuths, Fields.AUTHENTICATION_KEYS));
		assertEquals(externalAuths,
			adapter.authenticationList(RequestContext.of(selfSovereign), Maps.empty()));
		assertThrows(AuthException.class,
			() -> adapter.authenticationList(RequestContext.of(selfSovereign),
				Maps.of(Fields.DID, managedDid)));
		AString unregistered = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		assertThrows(NotFoundException.class,
			() -> adapter.authenticationList(engine.venueContext(),
				Maps.of(Fields.DID, unregistered)));
	}

	/**
	 * user:sudo is the explicit instruction to act as the user, and a call into
	 * the user: what it runs is the user's own, with the user's whole
	 * authority, and the delegate is its caller.
	 */
	@Test
	void sudoIsExplicitAndActsAsTheUser() throws Exception {
		AKeyPair ownerKey = AKeyPair.generate();
		AKeyPair delegateKey = AKeyPair.generate();
		AString owner = UCAN.toDIDKey(ownerKey.getAccountKey());
		AString delegate = UCAN.toDIDKey(delegateKey.getAccountKey());
		engine.getVenueState().users().create(owner);
		engine.getVenueState().users().create(delegate);
		long exp = (System.currentTimeMillis() / 1000) + 3600;
		AString grant = UCAN.create(ownerKey, delegateKey.getAccountKey(), exp,
			Vectors.of(
				Capability.create(owner, Abilities.ADMIN_SUDO),
				Capability.create(Strings.create(owner + "/v/test/ops/capturectx"),
					Strings.create("invoke"))),
			Vectors.empty()).toJWT(ownerKey);
		RequestContext delegateCtx = engine.withTransportGrants(
			RequestContext.of(delegate), Vectors.of(grant));

		// The grant is inert during an ordinary invocation.
		TestAdapter.CAPTURED_CTX.remove(delegate);
		engine.jobs().invokeInternal("v/test/ops/capturectx", Maps.of("mode", "ordinary"),
			delegateCtx).get(5, TimeUnit.SECONDS);
		assertEquals(delegate, TestAdapter.CAPTURED_CTX.get(delegate).getUserDID());

		// user:sudo is the explicit instruction; the grant only authorises it.
		TestAdapter.CAPTURED_CTX.remove(owner);
		ACell result = engine.jobs().invokeInternal("v/ops/user/sudo", Maps.of(
			Fields.DID, owner,
			Fields.OPERATION, "v/test/ops/capturectx",
			Fields.INPUT, Maps.of("mode", "sudo")), delegateCtx)
			.get(5, TimeUnit.SECONDS);
		assertEquals(Strings.create("sudo"), RT.getIn(result, "mode"));
		RequestContext captured = TestAdapter.CAPTURED_CTX.get(owner);
		assertNotNull(captured);
		assertEquals(owner, captured.getAuthorityDID(), "the user acts");
		assertEquals(owner, captured.getUserDID());
		assertEquals(delegate, captured.getCaller(), "called by the delegate");
		assertEquals(delegate, captured.getOrigin(), "who is still the one present");
		assertNull(captured.getCaps(), "with the user's whole authority");
		assertNull(captured.getProofs(), "which the delegate's grants neither bound nor add to");
	}

	/** Entering needs admin/sudo on the user, and then the user's own authority covers the operation. */
	@Test
	void sudoNeedsItsGrantAndNothingMore() throws Exception {
		AKeyPair ownerKey = AKeyPair.generate();
		AKeyPair delegateKey = AKeyPair.generate();
		AString owner = UCAN.toDIDKey(ownerKey.getAccountKey());
		AString delegate = UCAN.toDIDKey(delegateKey.getAccountKey());
		engine.getVenueState().users().create(owner);
		engine.getVenueState().users().create(delegate);
		long exp = (System.currentTimeMillis() / 1000) + 3600;

		RequestContext noSudo = proofContext(ownerKey, delegateKey, delegate, exp,
			Vectors.of(Capability.create(Strings.create(owner + "/v/test/ops/capturectx"),
				Strings.create("invoke"))));
		ExecutionException deniedSudo = assertThrows(ExecutionException.class,
			() -> invokeSudo(owner, noSudo));
		assertInstanceOf(AuthException.class, deniedSudo.getCause());
		assertTrue(deniedSudo.getCause().getMessage().contains("admin/sudo"));

		RequestContext sudoOnly = proofContext(ownerKey, delegateKey, delegate, exp,
			Vectors.of(Capability.create(owner, Abilities.ADMIN_SUDO)));
		assertNotNull(invokeSudo(owner, sudoOnly), "no grant for the operation itself is needed");
	}

	@Test
	void sudoRejectsTheUnauthenticatedPublicPrincipal() {
		AString publicDID = engine.publicPrincipal();
		AString target = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		AuthException denied = assertThrows(AuthException.class,
			() -> engine.sudoContext(RequestContext.of(publicDID), target));
		assertFalse(denied.getMessage().isBlank());
	}

	private static RequestContext proofContext(AKeyPair ownerKey, AKeyPair delegateKey,
			AString delegate, long exp, convex.core.data.AVector<ACell> capabilities) {
		AString jwt = UCAN.create(ownerKey, delegateKey.getAccountKey(), exp,
			capabilities, Vectors.empty()).toJWT(ownerKey);
		return engine.withTransportGrants(RequestContext.of(delegate), Vectors.of(jwt));
	}

	private static ACell invokeSudo(AString owner, RequestContext ctx) throws Exception {
		return engine.jobs().invokeInternal("v/ops/user/sudo", Maps.of(
			Fields.DID, owner,
			Fields.OPERATION, "v/test/ops/capturectx",
			Fields.INPUT, Maps.empty()), ctx).get(5, TimeUnit.SECONDS);
	}

	private static ACell create(AMap<AString, ACell> input) throws Exception {
		return engine.jobs().invokeInternal("v/ops/user/create", input,
			engine.venueContext()).get(5, TimeUnit.SECONDS);
	}
}
