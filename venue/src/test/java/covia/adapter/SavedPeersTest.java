package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.test.IntegrationTest;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

class SavedPeersTest {
	private final Engine engine = TestEngine.ENGINE;
	private final P2PAdapter adapter = engine.findAdapter(P2PAdapter.class);
	private final String node = UCAN.toDIDKey(AKeyPair.generate().getAccountKey()).toString();
	private final ACell named = Maps.of("did", node, "name", "Desk");
	private final ACell key = Maps.of("did", node);
	private AString owner;
	private RequestContext alice;

	@BeforeEach void setup(TestInfo info) {
		owner = TestEngine.uniqueDID(info);
		alice = engine.context(owner);
	}

	private ACell run(RequestContext ctx, String op, ACell input) throws Exception {
		return engine.jobs().invokeInternal("v/ops/p2p/" + op, input, ctx).get(5, TimeUnit.SECONDS);
	}

	private void denied(RequestContext ctx, String op, ACell input) {
		Exception ex = assertThrows(ExecutionException.class, () -> run(ctx, op, input));
		assertInstanceOf(AuthException.class, ex.getCause());
	}

	@Test void operationsAndHostShareOnlyTheCallersOfflineDirectory() throws Exception {
		var user = engine.admitUser(owner);
		SavedPeers host = adapter.savedPeers(alice);
		assertNull(host.value());
		var before = run(engine.venueContext(), "peers", Maps.empty());
		try (var subscription = adapter.subscribe(event -> fail("Private state reached a peer event"))) {
			assertEquals(Maps.of("saved", true), run(alice, "save", named));
			assertEquals(Map.of(node, "Desk"), host.list());
			ACell previous = host.value();
			assertNotNull(previous);
			assertEquals(Maps.of("peers", Vectors.of(named)), run(alice, "saved", Maps.empty()));
			assertEquals(Maps.of("peers", Vectors.empty()), run(engine.venueContext(), "saved", Maps.empty()));
			assertEquals(before, run(engine.venueContext(), "peers", Maps.empty()));
			host.save(node, "Office");
			assertNotEquals(previous, host.value());
			run(alice, "save", key);
			assertEquals(Map.of(node, ""), host.list());
			assertEquals(Maps.of("peers", Vectors.of(key)), run(alice, "saved", Maps.empty()));
			assertEquals(Maps.of("removed", true), run(alice, "forget", key));
			assertEquals(Maps.of("removed", false), run(alice, "forget", key));
			assertTrue(host.list().isEmpty());
			assertTrue(user.jobs().getAll().isEmpty());
		}
	}

	@Test void recordedEditsHidePrivateInputsAndOperateAsTheAgent() throws Exception {
		engine.admitUser(owner);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("writer")).withCaps(Vectors.of(
			Capability.create(Strings.create("v/ops/p2p/save"), Abilities.INVOKE),
			Capability.create(owner.append("/x/p2p"), Abilities.P2P_SAVED_SAVE)));
		var job = engine.jobs().invokeOperation("v/ops/p2p/save", named, agent);
		assertEquals(Maps.of("saved", true), job.awaitResult(5000));
		ACell recorded = engine.jobs().getJobData(job.getID(), alice);
		assertEquals(Fields.HIDDEN, RT.getIn(recorded, Fields.INPUT, Fields.DID));
		assertEquals(Fields.HIDDEN, RT.getIn(recorded, Fields.INPUT, Fields.NAME));
		assertTrue(adapter.savedPeers(alice).list().isEmpty());
		assertThrows(AuthException.class, adapter.savedPeers(agent)::list);
		assertEquals(Map.of(node, "Desk"),
			adapter.savedPeers(RequestContext.ofAgent(owner, Strings.create("writer"))).list());
	}

	private RequestContext limited(AString ability) {
		return alice.withCaps(Vectors.of(
			Capability.create(Strings.create("v/ops/p2p/"), Abilities.INVOKE),
			Capability.create(owner.append("/x/p2p"), ability)));
	}

	@Test void eachActionRequiresItsOwnGrantAndNoCallerCanSelectAnotherDirectory() throws Exception {
		RequestContext writer = limited(Abilities.P2P_SAVED_SAVE);
		RequestContext reader = limited(Abilities.P2P_SAVED_READ);
		RequestContext remover = limited(Abilities.P2P_SAVED_FORGET);
		run(writer, "save", named);
		denied(writer, "saved", Maps.empty());
		assertThrows(AuthException.class, adapter.savedPeers(writer)::value);
		denied(reader, "forget", key);
		denied(remover, "save", named);
		denied(limited(Abilities.P2P_READ), "saved", Maps.empty());
		denied(limited(Abilities.P2P_MANAGE), "save", named);
		assertThrows(AuthException.class, () -> adapter.savedPeers(RequestContext.ANONYMOUS));
		assertThrows(AuthException.class, () -> adapter.savedPeers(RequestContext.of(engine.publicPrincipal())));
		RequestContext bob = engine.context(UCAN.toDIDKey(AKeyPair.generate().getAccountKey()));
		for (String op : new String[] {"saved", "save", "forget"}) {
			var attack = Maps.of("owner", owner, "did", node);
			assertInstanceOf(InvalidInputException.class,
				assertThrows(ExecutionException.class, () -> run(bob, op, attack)).getCause());
		}
		assertEquals(Map.of(node, "Desk"), adapter.savedPeers(reader).list());
		assertTrue(adapter.savedPeers(bob).list().isEmpty());
		assertTrue(adapter.savedPeers(remover).forget(node));
	}

	@Test void agentHasItsOwnSlotAndAccountDeletionFencesRetainedHandles() throws Exception {
		engine.admitUser(owner);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("scout"));
		var agentPeers = adapter.savedPeers(agent);
		var mine = adapter.savedPeers(alice);
		mine.save(node, "Mine");
		assertTrue(agentPeers.list().isEmpty());
		agentPeers.save(node, "Scout");
		assertEquals(Map.of(node, "Mine"), mine.list());
		engine.deleteAgentState(agent.getAuthorityDID());
		assertTrue(agentPeers.list().isEmpty());
		var state = engine.adapterState("p2p");
		assertFalse(RT.ensureMap(state.read(state.userPath(owner, ""))).containsKey(agent.getAuthorityDID()));
		assertEquals(Map.of(node, "Mine"), mine.list());
		agentPeers.save(node, null);
		engine.deleteUser(engine.venueContext(), owner);
		assertThrows(AuthException.class, mine::list);
		engine.admitUser(owner);
		assertThrows(AuthException.class, () -> agentPeers.save(node, "Late"));
		assertThrows(AuthException.class, mine::value);
		assertTrue(adapter.savedPeers(alice).list().isEmpty());
		assertTrue(adapter.savedPeers(agent).list().isEmpty());
	}

	@Test void validatesKeysAndLabelsBeforeMutation() throws Exception {
		var refs = adapter.savedPeers(alice);
		for (String bad : new String[] {"", "did:web:example.com", node + "#key", " " + node, "x".repeat(1000)}) {
			assertThrows(InvalidInputException.class, () -> refs.save(bad, "Name"));
			assertThrows(InvalidInputException.class, () -> refs.forget(bad));
		}
		for (String bad : new String[] {"x".repeat(65), "<HTML>img", "a\nb", "a\u202eb"}) {
			assertThrows(InvalidInputException.class, () -> refs.save(node, bad));
		}
		assertInstanceOf(InvalidInputException.class, assertThrows(ExecutionException.class, () ->
			run(alice, "save", Maps.of(Fields.DID, node, Fields.NAME, 42L))).getCause());
		assertNull(refs.value());
		String label = "🌙".repeat(64);
		refs.save(node, " " + label + " ");
		assertEquals(Map.of(node, label), refs.list());
		refs.save(node, "");
		assertEquals(Map.of(node, ""), refs.list());
	}

	@Test @IntegrationTest void startupMigrationAndRestartWithNoJoinedNode() throws Exception {
		var application = TestEngine.application();
		var identity = AKeyPair.generate();
		Engine first = application.mount(identity, Maps.empty());
		try {
			first.launch(e -> {
				P2PAdapter p2p = e.findAdapter(P2PAdapter.class);
				var home = p2p.savedPeers(e.context(owner));
				var operator = p2p.savedPeers(e.venueContext());
				assertThrows(InvalidInputException.class, () -> home.inVenue(engine.getVenueState()));
				assertNull(e.getVenueState().users().user(owner));
				assertThrows(IllegalStateException.class, () -> e.getVenueState().execute(draft -> {
					home.inVenue(draft).save(node, "abort");
					throw new IllegalStateException();
				}));
				assertNull(home.value());
				e.getVenueState().execute(draft -> {
					home.inVenue(draft).save(node, "Home");
					operator.inVenue(draft).save(node, "Venue");
				});
				return CompletableFuture.completedFuture(null);
			});
			first.flush();
			assertTrue(first.disableAdapter("p2p"));
			assertNull(first.findAdapter(P2PAdapter.class));
			assertTrue(first.enableAdapter("p2p"));
			assertEquals(Map.of(node, "Home"), first.findAdapter(P2PAdapter.class).savedPeers(first.context(owner)).list());
		} finally {
			first.close();
		}
		Engine second = application.mount(identity, Maps.empty());
		try {
			second.launch(e -> {
				var p2p = e.findAdapter(P2PAdapter.class);
				assertEquals(Map.of(node, "Home"), p2p.savedPeers(e.context(owner)).list());
				assertEquals(Map.of(node, "Venue"), p2p.savedPeers(e.venueContext()).list());
				return CompletableFuture.completedFuture(null);
			});
		} finally {
			second.close();
		}
	}
}
