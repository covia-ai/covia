package covia.adapter.messaging;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.venue.Credentials;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.SecretStore;
import covia.venue.TestEngine;

/**
 * A bot acts on its own account with its creator's authority, as its
 * conversations do: a bot an agent created uses its user's credentials, and
 * runs a relay's hooks, only as far as that agent may
 * ({@link AMessagingAdapter#bindingContext}).
 */
class MessagingBindingAuthorityTest {
	private static Engine engine;

	@BeforeAll static void start() {
		engine = Engine.createTemp(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true)));
		Engine.addDemoAssets(engine);
	}
	@AfterAll static void stop() { engine.close(); }

	private void createAgent(AString owner, String id, ACell caps) {
		Job job = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, caps)), RequestContext.of(owner));
		TestEngine.awaitJob(job, Job::isFinished, 10000, () -> "agent:create never finished");
		assertEquals(Status.COMPLETE, job.getStatus(), job::getErrorMessage);
	}

	@Test void aBotAnAgentCreatedUsesOnlyWhatTheAgentMay(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		engine.getVenueState().users().ensure(owner).secrets().store("token", "bot-credential", SecretStore.keys(engine.getKeyPair()));
		TestMessagingAdapter adapter = new TestMessagingAdapter("binding-authority", owner);
		engine.registerAdapter(adapter);
		ACell manage = Capability.create(Strings.create(adapter.getName() + "/"), Strings.create(adapter.getName() + "/manage"));
		createAgent(owner, "maker", Vectors.of(manage));
		AString maker = Principals.agentDID(owner, Strings.create("maker"));

		adapter.handleCreate(engine.context(owner, maker), Maps.of(Fields.NAME, "made", Fields.TOKEN, "s/token"));
		TestMessagingAdapter.Bot made = adapter.runner(owner, "made");
		RequestContext acting = adapter.bindingContext(made);
		assertEquals(maker, acting.getAuthorityDID());
		assertFalse(engine.authorityCovers(acting, Strings.create(owner + "/w/x"), Capability.CRUD_WRITE),
			"the bot holds the agent's authority, not its user's");
		assertThrows(AuthException.class, () -> adapter.resolveCredential("s/token", made));

		// The same bot made by the user itself, and an agent allowed the secret, use it
		adapter.create(owner);
		assertEquals("bot-credential", adapter.resolveCredential("s/token", adapter.runner(owner, "runtime")));
		createAgent(owner, "trusted", Vectors.of(manage, Capability.create(Strings.create("s/token"), Abilities.SECRET_USE)));
		adapter.handleCreate(engine.context(owner, Principals.agentDID(owner, Strings.create("trusted"))),
			Maps.of(Fields.NAME, "trusted", Fields.TOKEN, "s/token"));
		assertEquals("bot-credential", adapter.resolveCredential("s/token", adapter.runner(owner, "trusted")));

		// One no header can hold is refused where it is to be sent, naming the reference alone
		engine.getVenueState().users().ensure(owner).secrets().store("token", "two\nlines", SecretStore.keys(engine.getKeyPair()));
		assertEquals(Credentials.NOT_SENDABLE.formatted("'s/token'"), assertThrows(InvalidInputException.class,
			() -> adapter.resolveCredential("s/token", adapter.runner(owner, "runtime"), "https://example.com/")).getMessage());
	}

	@Test void aRetiredBindingCannotInheritItsReplacementOrOutliveItsCreator(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		engine.admitUser(owner);
		TestMessagingAdapter adapter = new TestMessagingAdapter("binding-creator", owner);
		adapter.configureOwner("configured");
		engine.registerAdapter(adapter);
		ACell manage = Capability.create(Strings.create(adapter.getName() + "/"), Strings.create(adapter.getName() + "/manage"));
		createAgent(owner, "maker", Vectors.of(manage));
		AString maker = Principals.agentDID(owner, Strings.create("maker"));
		RequestContext agent = engine.context(owner, maker);
		adapter.handleCreate(agent, Maps.of(Fields.NAME, "runtime", Fields.TOKEN, "s/token"));
		var retired = adapter.runner(owner, "runtime");
		adapter.delete(owner);
		adapter.create(owner);
		assertThrows(UnavailableException.class, () -> adapter.bindingContext(retired));
		assertEquals(owner, adapter.bindingContext(adapter.runner(owner, "runtime")).getAuthorityDID());

		adapter.handleCreate(agent, Maps.of(Fields.NAME, "owned", Fields.TOKEN, "s/token"));
		var owned = adapter.runner(owner, "owned");
		String sessions = adapter.userStatePath(owner, "sessions/owned");
		adapter.state(owner).write(sessions, Maps.empty());
		Job deletion = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "maker", Fields.REMOVE, true), RequestContext.of(owner));
		TestEngine.awaitJob(deletion, Job::isFinished, 10000, () -> "agent:delete never finished");
		assertEquals(Status.COMPLETE, deletion.getStatus(), deletion::getErrorMessage);
		assertFalse(owned.running);
		assertNull(adapter.state().read(sessions));
		assertNull(adapter.state().read(adapter.userStatePath(owner, "bots/owned")));
		assertTrue(adapter.runner(owner, "runtime").running);
		assertTrue(adapter.runner("configured").running);
		createAgent(owner, "maker", Vectors.of(manage));
		adapter.rearmRuntimeBots();
		assertNull(adapter.runner(owner, "owned"));
		assertThrows(UnavailableException.class, () -> adapter.bindingContext(owned));
	}

	/** A bot runs its operation for whoever its channel lets through, so with
	 * all of its user's authority it is still not the user in person. */
	@Test void aBotIsNeverItsUserInPerson(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		engine.getVenueState().users().ensure(owner).secrets().store("token", "bot-credential", SecretStore.keys(engine.getKeyPair()));
		TestMessagingAdapter adapter = new TestMessagingAdapter("binding-in-person", owner);
		engine.registerAdapter(adapter);
		adapter.create(owner);
		RequestContext acting = adapter.bindingContext(adapter.runner(owner, "runtime"));
		assertTrue(engine.holdsAuthorityOf(acting, owner), "the bot holds all of its user's authority");
		assertNull(acting.getOrigin(), "but nobody authenticated as the user");
		assertEquals(Engine.NOT_IN_PERSON, engine.inPersonDenial(acting));

		Job asked = engine.jobs().invokeOperation("v/ops/hitl/request",
			covia.grid.hitl.Hitl.request("Pay invoice").ask(covia.grid.hitl.Hitl.approval("pay", "Approve payment?").required()).build(),
			RequestContext.of(owner));
		assertEquals(Status.INPUT_REQUIRED, asked.getStatus(), asked::getErrorMessage);
		try {
			Job answer = engine.jobs().invokeOperation("v/ops/hitl/respond",
				covia.grid.hitl.Hitl.answer(asked.getID().toHexString()).answer("pay", true).build(), acting);
			TestEngine.awaitJob(answer, Job::isFinished, 10000, () -> "hitl:respond never finished");
			assertEquals(Status.FAILED, answer.getStatus(), "a bot may not answer its user's approval requests");
			assertEquals(Engine.NOT_IN_PERSON, answer.getErrorMessage());
			assertEquals(Status.INPUT_REQUIRED, asked.getStatus(), "the request stays open");
		} finally {
			asked.cancel();
		}
	}
}
