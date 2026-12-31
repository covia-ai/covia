package covia.adapter;

import static covia.api.Fields.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

class SocialLifecycleTest {
	private static final String OPS = "v/ops/social/room/";

	@Test void restartResumesObservationAndRetryButNeverRestartsAWait() throws Exception {
		var venue = TestEngine.restartable(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true)));
		var owner = RequestContext.of(convex.auth.did.DID.forKey(venue.key().getAccountKey()).append(":u:alice"));
		var oldId = Blob.fromHex("12".repeat(16));
		var otherId = Blob.fromHex("34".repeat(16));
		var otherManager = Maps.of("private", "another account");
		var otherPolicy = Maps.of(PRINCIPAL, "did:example:bob");
		var old = Maps.of(ROOMS, Index.create(oldId, Maps.of("private", "opaque old manager")).assoc(otherId, otherManager),
			ROOM, Maps.of(otherId.toHexString(), otherPolicy, oldId.toHexString(), Maps.of(PRINCIPAL, owner.getUserDID(), OWNER, owner.getAuthorityDID(),
				PUBLIC, Vectors.of("read"), HISTORY, Vectors.of("private post"))));
		AString id;
		ACell before;
		ACell post;
		Engine first = venue.start();
		try {
			first.adapterState("social").set(old);
			Engine.addDemoAssets(first);
			var social = (SocialAdapter) first.getAdapter("social");
			assertNull(social.checkStateMigration(List.of(old, Maps.of(SocialAdapter.LEGACY, old))));
			assertEquals(1, first.getVenueState().adapterVersion("social"));
			assertEquals(Maps.of(SocialAdapter.LEGACY, old), first.adapterState("social").get());
			assertEquals(Maps.of(ROOMS, Vectors.empty()), first.jobs().invokeInternal(OPS + "list", Maps.empty(), owner).join());
			var made = first.jobs().invokeInternal(OPS + "create", Maps.of(NAME, "Test"), owner).join();
			id = RT.ensureString(RT.getIn(made, ROOM));
			var read = first.jobs().invokeInternal(OPS + "read", Maps.of(ROOM, id), owner).join();
			before = RT.getIn(read, OBSERVATION);
			var request = Maps.of(ROOM, id, OBSERVATION, before);
			var wait = first.jobs().invokeOperation(OPS + "wait", request, owner);
			assertEquals(1, social.pendingWaits());
			wait.cancel();
			assertEquals(0, social.pendingWaits());

			var stopped = first.jobs().invokeInternal(OPS + "wait", request, owner).orTimeout(5, TimeUnit.SECONDS);
			assertEquals(1, social.pendingWaits());
			assertTrue(first.disableAdapter("social"));
			assertInstanceOf(UnavailableException.class, assertThrows(CompletionException.class, stopped::join).getCause());
			assertEquals(0, social.pendingWaits());
			assertThrows(UnavailableException.class, () -> social.posts(owner, id));
			assertTrue(first.enableAdapter("social"));
			post = first.jobs().invokeInternal(OPS + "post", Maps.of(ROOM, id, TEXT, "one", REQUEST_ID, "retry"), owner).join();
			first.flush();
		} finally {
			first.close();
		}

		Engine second = venue.start();
		try {
			Engine.addDemoAssets(second);
			assertEquals(old, RT.getIn(second.adapterState("social").get(), SocialAdapter.LEGACY));
			assertEquals(post, second.jobs().invokeInternal(OPS + "post",
				Maps.of(ROOM, id, TEXT, "one", REQUEST_ID, "retry"), owner).join());
			var page = second.jobs().invokeInternal(OPS + "wait", Maps.of(ROOM, id, OBSERVATION, before, TIMEOUT, 0), owner).join();
			assertEquals(Vectors.of(post), RT.getIn(page, POSTS));
			var agent = RequestContext.ofAgent(owner.getUserDID(), Strings.create("helper"));
			var other = second.jobs().invokeInternal(OPS + "create", Maps.of(NAME, "Agent"), agent).join();
			assertEquals(agent.getAuthorityDID(), RT.getIn(other, OWNER));
			second.deleteAgentState(agent.getAuthorityDID());
			assertEquals(owner.getAuthorityDID(), RT.getIn(second.resolvePath(
				Strings.create(SocialAdapter.VIEW_PATH + "/" + RT.getIn(other, ROOM)), owner), OWNER));
			second.deleteUser(second.venueContext(), owner.getUserDID());
			assertEquals(Maps.of(ROOMS, Index.create(otherId, otherManager), ROOM, Maps.of(otherId.toHexString(), otherPolicy)),
				RT.getIn(second.adapterState("social").get(), SocialAdapter.LEGACY));
			second.admitUser(owner.getUserDID());
			var social = (SocialAdapter) second.getAdapter("social");
			assertThrows(NotFoundException.class, () -> social.posts(owner, id));
		} finally {
			second.close();
		}
	}

	@Test void unknownLegacyShapeIsRefused() {
		var step = new SocialAdapter.ArchiveLegacyRooms();
		assertThrows(IllegalStateException.class, () -> step.apply(Maps.of("unrecognised", true)));
	}
}
