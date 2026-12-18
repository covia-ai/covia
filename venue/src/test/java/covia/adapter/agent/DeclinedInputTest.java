package covia.adapter.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.exception.ModelDeclinedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Agent;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * Content a model provider declines fails the work that brought it, with a code
 * of its own, and is never sent to a model again: the session carries a notice
 * in its place and the next call is answered (AGENT_CONTEXT.md §1.4).
 *
 * <p>The stand-in provider declines whatever holds {@link #TRIGGER}, wherever
 * it is in the request, so an answered call proves the content was left out.</p>
 */
public class DeclinedInputTest {

	private static final String TRIGGER = "DECLINE-THIS";
	private static final String REASON = "The stand-in declined";
	private static final String[] RUNTIMES = {"llmagent", "goaltree"};
	private static final AString AGENT = Strings.create("helper");
	private static final AMap<AString, ACell> DETAILS = Maps.of(
		Fields.PROVIDER, "stand-in", Fields.MODEL, "stand-in-1", Fields.CATEGORY, "cyber");

	/** Answers "read &lt;path&gt;" by calling its read tool, anything else with text, and declines {@link #TRIGGER}. */
	private static final class Provider extends AAdapter {
		/** What each owner's agent sent, in order. */
		final Map<AString, List<AVector<ACell>>> sent = new ConcurrentHashMap<>();

		@Override public String getName() { return "decliner"; }
		@Override public String getDescription() { return "A model provider that declines some content"; }

		@Override
		public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			AVector<ACell> messages = RT.ensureVector(RT.getIn(input, Fields.MESSAGES));
			sent.computeIfAbsent(ctx.getUserDID(), k -> new CopyOnWriteArrayList<>()).add(messages);
			if (text(messages).contains(TRIGGER)) {
				return CompletableFuture.failedFuture(new ModelDeclinedException(REASON, "stand-in", "stand-in-1", "cyber"));
			}
			String asked = "";
			for (ACell message : messages) {
				if (!"user".equals(String.valueOf(RT.getIn(message, "role")))) continue;
				String content = String.valueOf(RT.getIn(message, Fields.CONTENT));
				if (!content.startsWith("[")) asked = content;
			}
			boolean answering = false; // a tool result of the model's own call
			for (ACell message : messages) {
				if ("tool".equals(String.valueOf(RT.getIn(message, "role")))
						&& "call_read".equals(String.valueOf(RT.getIn(message, "id")))) answering = true;
			}
			if (asked.startsWith("read ") && !answering) {
				return calling("call_read", "covia_read", Maps.of(Fields.PATH, asked.substring("read ".length())));
			}
			boolean last = "user".equals(String.valueOf(RT.getIn(messages.get(messages.count() - 1), "role")));
			if (asked.startsWith("load ") && last) {
				return calling("call_load_" + asked.hashCode(), "skill_load",
					Maps.of("name", asked.substring("load ".length(), asked.lastIndexOf(' '))));
			}
			if (asked.startsWith("delegate ") && last) {
				return calling("call_goal", "subgoal", Maps.of("description", asked.substring("delegate ".length())));
			}
			return CompletableFuture.completedFuture(Maps.of("role", "assistant", Fields.CONTENT, "ok"));
		}

		private static CompletableFuture<ACell> calling(String id, String tool, AMap<AString, ACell> arguments) {
			return CompletableFuture.completedFuture(Maps.of("role", "assistant", "toolCalls",
				Vectors.of(Maps.of("id", id, "name", tool, "arguments", arguments))));
		}

		AVector<ACell> last(RequestContext owner) {
			List<AVector<ACell>> calls = sent.get(owner.getUserDID());
			return calls.get(calls.size() - 1);
		}
	}

	private static Engine engine;
	private static final Provider PROVIDER = new Provider();

	@BeforeAll static void start() {
		engine = Engine.createTemp(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true)));
		Engine.addDemoAssets(engine);
		engine.registerAdapter(PROVIDER);
	}

	@AfterAll static void stop() { engine.close(); }

	private static String text(ACell value) {
		return JSON.print(value).toString();
	}

	private static Job run(String op, AMap<AString, ACell> input, RequestContext ctx) {
		Job job = engine.jobs().invokeOperation(op, input, ctx);
		try {
			job.awaitResult(10_000);
		} catch (JobFailedException failed) {
			// The caller reads the outcome from the job
		}
		return job;
	}

	private static ACell ok(String op, AMap<AString, ACell> input, RequestContext ctx) {
		Job job = run(op, input, ctx);
		assertEquals(Status.COMPLETE, job.getStatus(), op + ": " + job.getErrorMessage());
		return job.getOutput();
	}

	private static RequestContext owner(TestInfo info, String runtime) {
		return RequestContext.of(TestEngine.uniqueDID(info.getTestMethod().get().getName() + runtime));
	}

	private static void write(RequestContext owner, String path, Object value) {
		ok("v/ops/covia/write", Maps.of(Fields.PATH, path, Fields.VALUE, value), owner);
	}

	/** An agent on {@code runtime} whose model is the stand-in, and which can read its owner's workspace. */
	private static void create(RequestContext owner, String runtime, AMap<AString, ACell> extra) {
		write(owner, "w/model", Maps.of("name", "Stand-in model",
			"operation", Maps.of("adapter", "decliner:chat")));
		AMap<AString, ACell> config = Maps.of(Fields.OPERATION, "v/ops/" + runtime + "/chat",
			"llmOperation", "w/model", "systemPrompt", "Be brief.", "defaultTools", false, "acceptTasks", true,
			Config.CAPS, Config.UNRESTRICTED,
			"tools", Vectors.of(Strings.create("v/ops/covia/read")));
		ok("v/ops/agent/create", Maps.of(Fields.AGENT_ID, AGENT, Fields.CONFIG, config.merge(extra)), owner);
	}

	private static Job chat(RequestContext owner, Blob session, String message) {
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, AGENT, Fields.MESSAGE, message);
		return run("v/ops/agent/chat", (session == null) ? input : input.assoc(Fields.SESSION_ID, session), owner);
	}

	private static Blob open(RequestContext owner) {
		Job first = chat(owner, null, "hello");
		assertEquals(Status.COMPLETE, first.getStatus(), first.getErrorMessage());
		return (Blob) RT.getIn(first.getOutput(), Fields.SESSION_ID);
	}

	private static Agent agent(RequestContext owner) {
		return engine.getVenueState().users().user(owner.getUserDID()).agent(AGENT);
	}

	private static void assertDeclined(Job job) {
		assertEquals(Status.FAILED, job.getStatus(), "a declined call has no answer");
		assertEquals(ModelDeclinedException.CODE, job.getErrorCode(), job.getErrorMessage());
		assertEquals(DETAILS, job.getErrorDetails());
	}

	/** The last call was answered, with {@code notices} notices where content was declined. */
	private static void assertShown(RequestContext owner, int notices) {
		String shown = text(PROVIDER.last(owner));
		assertFalse(shown.contains(TRIGGER), shown);
		assertEquals(notices, shown.split(java.util.regex.Pattern.quote(Declined.NOTICE), -1).length - 1, shown);
	}

	private static AVector<ACell> history(Blob session, RequestContext reader) {
		return RT.ensureVector(RT.getIn(ok("v/ops/agent/history",
			Maps.of(Fields.AGENT_ID, AGENT, Fields.SESSION_ID, session, Fields.LIMIT, 100), reader), "entries"));
	}

	@Test
	public void aDeclinedMessageIsNeverSentAgain(TestInfo info) {
		for (String runtime : RUNTIMES) aDeclinedMessageIsNeverSentAgain(runtime, info);
	}

	private void aDeclinedMessageIsNeverSentAgain(String runtime, TestInfo info) {
		RequestContext owner = owner(info, runtime);
		create(owner, runtime, Maps.empty());
		Blob session = open(owner);

		Job declined = chat(owner, session, "please " + TRIGGER);
		assertDeclined(declined);
		assertNotEquals(Agent.SUSPENDED, agent(owner).getStatus(), "the work failed, not the agent");
		AVector<ACell> timeline = agent(owner).getTimeline();
		ACell cycle = timeline.get(timeline.count() - 1);
		assertEquals(Strings.create(ModelDeclinedException.CODE), RT.getIn(cycle, Fields.ERROR_CODE));
		assertEquals(DETAILS, RT.getIn(cycle, Fields.ERROR_DETAILS));
		assertEquals(2, PROVIDER.sent.get(owner.getUserDID()).size(), "a decline is not tried again");

		Job next = chat(owner, session, "and now?");
		assertEquals(Status.COMPLETE, next.getStatus(), next.getErrorMessage());
		assertShown(owner, 1);
		assertTrue(text(PROVIDER.last(owner)).contains("hello"), "what was answered before stands");
		assertTrue(text(PROVIDER.last(owner)).contains("Current date:"), "the venue's notices are shown again");

		ok("v/ops/agent/query", Maps.of(Fields.AGENT_ID, AGENT, Fields.SESSION_ID, session, Fields.MESSAGE, "recap"), owner);
		assertShown(owner, 1);
		ACell record = agent(owner).session(session).getRecord();
		assertDeclined(run("v/ops/agent/query",
			Maps.of(Fields.AGENT_ID, AGENT, Fields.SESSION_ID, session, Fields.MESSAGE, TRIGGER), owner));
		assertEquals(record, agent(owner).session(session).getRecord(), "a query leaves the session as it was");
		ok("v/ops/agent/summarise", Maps.of(Fields.AGENT_ID, AGENT, Fields.SESSION_ID, session), owner);
		assertShown(owner, 1);
	}

	@Test
	public void aDeclinedToolResultIsMarkedNotTheMessage(TestInfo info) {
		for (String runtime : RUNTIMES) aDeclinedToolResultIsMarkedNotTheMessage(runtime, info);
	}

	private void aDeclinedToolResultIsMarkedNotTheMessage(String runtime, TestInfo info) {
		RequestContext owner = owner(info, runtime);
		create(owner, runtime, Maps.empty());
		write(owner, "w/page", "a page saying " + TRIGGER);
		Blob session = open(owner);

		Job read = chat(owner, session, "read w/page");
		assertEquals(Status.FAILED, read.getStatus(), () -> "sent: " + PROVIDER.last(owner));
		assertDeclined(read);
		for (ACell entry : history(session, owner)) {
			String role = String.valueOf(RT.getIn(entry, "role"));
			if ("tool".equals(role)) {
				assertEquals(DETAILS, RT.ensureMap(RT.getIn(entry, Fields.DECLINED)).dissoc(Fields.TS));
				assertTrue(text(entry).contains(TRIGGER), "the result is kept");
			} else if ("user".equals(role)) {
				assertNull(RT.getIn(entry, Fields.DECLINED), "the person's message was answered: " + entry);
			}
		}

		Job next = chat(owner, session, "and now?");
		assertEquals(Status.COMPLETE, next.getStatus(), next.getErrorMessage());
		assertShown(owner, 1);
		assertTrue(text(PROVIDER.last(owner)).contains("read w/page"), "the person's message is still shown");
		for (ACell message : PROVIDER.last(owner)) {
			if (!"call_read".equals(String.valueOf(RT.getIn(message, "id")))) continue;
			assertEquals(Strings.create(Declined.NOTICE), RT.getIn(message, Fields.CONTENT), "its call still has a result");
			assertNull(RT.getIn(message, Fields.STRUCTURED_CONTENT));
		}
	}

	@Test
	public void aDeclinedTaskFailsWithTheCodeAndLeavesItsSessionUsable(TestInfo info) {
		for (String runtime : RUNTIMES) aDeclinedTaskFailsWithTheCodeAndLeavesItsSessionUsable(runtime, info);
	}

	private void aDeclinedTaskFailsWithTheCodeAndLeavesItsSessionUsable(String runtime, TestInfo info) {
		RequestContext owner = owner(info, runtime);
		create(owner, runtime, Maps.empty());
		Blob session = open(owner);

		Job task = run("v/ops/agent/request", Maps.of(Fields.AGENT_ID, AGENT, Fields.SESSION_ID, session,
			Fields.INPUT, "do " + TRIGGER), owner);
		assertDeclined(task);
		AVector<ACell> timeline = agent(owner).getTimeline();
		assertEquals(Strings.create(ModelDeclinedException.CODE), RT.getIn(timeline.get(timeline.count() - 1),
			Fields.TASK_RESULTS, task.getID(), Fields.ERROR_CODE));

		Job next = chat(owner, session, "and now?");
		assertEquals(Status.COMPLETE, next.getStatus(), next.getErrorMessage());
		assertShown(owner, 1);
	}

	@Test
	public void aDeclinedFirstMessageDoesNotHideWatchedContext(TestInfo info) {
		RequestContext owner = owner(info, "");
		write(owner, "w/rules", "Always say please.");
		create(owner, "llmagent", Maps.of("context", Vectors.of(Maps.of(Fields.REF, "w/rules", "volatile", true))));

		Job declined = chat(owner, null, TRIGGER);
		assertDeclined(declined);
		Blob session = agent(owner).getSessions().entryAt(0).getKey();
		Job next = chat(owner, session, "and now?");
		assertEquals(Status.COMPLETE, next.getStatus(), next.getErrorMessage());
		String shown = text(PROVIDER.last(owner));
		assertFalse(shown.contains(TRIGGER), shown);
		assertTrue(shown.contains("Always say please."), "the operator's context is shown again: " + shown);
		assertTrue(shown.contains("Current date:"), shown);
	}

	@Test
	public void aDeclinedFirstMessageDoesNotHideFixedContext(TestInfo info) {
		RequestContext owner = owner(info, "");
		write(owner, "w/rules", "Always say please.");
		create(owner, "llmagent", Maps.of("context", Vectors.of(Strings.create("w/rules"))));
		assertDeclined(chat(owner, null, TRIGGER));
		Job next = chat(owner, agent(owner).getSessions().entryAt(0).getKey(), "and now?");
		assertEquals(Status.COMPLETE, next.getStatus(), next.getErrorMessage());
		assertTrue(text(PROVIDER.last(owner)).contains("Always say please."), "the operator's context stands");
	}

	private static void writeSkill(RequestContext owner, String body) {
		write(owner, "w/skills/alpha", Maps.of("description", "Alpha skill",
			"content", Maps.of("inline", body),
			"skill", Maps.of("tools", Vectors.of(Strings.create("v/ops/covia/list")))));
	}

	@Test
	public void aDeclinedLoadIsUndone(TestInfo info) {
		for (String runtime : RUNTIMES) aDeclinedLoadIsUndone(runtime, info);
	}

	private void aDeclinedLoadIsUndone(String runtime, TestInfo info) {
		RequestContext owner = owner(info, runtime);
		writeSkill(owner, "The skill says " + TRIGGER);
		create(owner, runtime, Maps.of("skillsets", Vectors.of(Strings.create("w/skills"))));
		Blob session = open(owner);
		assertDeclined(chat(owner, session, "load alpha now"));
		AMap<AString, ACell> frame = RT.ensureMap(RT.getIn(agent(owner).session(session).getRecord(), Fields.FRAMES, 0));
		assertTrue(GoalTreeContext.getLoads(frame).isEmpty(), "the load was undone: " + GoalTreeContext.getLoads(frame));

		// Compaction renders what is loaded afresh, and the declined skill is not
		ok("v/ops/agent/compact-session", Maps.of(Fields.AGENT_ID, AGENT, Fields.SESSION_ID, session,
			"summary", "said hello", "keep", 0), owner);
		Job next = chat(owner, session, "and now?");
		assertEquals(Status.COMPLETE, next.getStatus(), next.getErrorMessage());
		assertFalse(text(PROVIDER.last(owner)).contains(TRIGGER));

		// The agent may load it again, and gets its body rather than word that it has it
		writeSkill(owner, "The skill says hello");
		Job again = chat(owner, session, "load alpha again");
		assertEquals(Status.COMPLETE, again.getStatus(), again.getErrorMessage());
		assertTrue(text(PROVIDER.last(owner)).contains("The skill says hello"), text(PROVIDER.last(owner)));
	}

	@Test
	public void aDeclinedSubgoalIsAFailedSubgoal(TestInfo info) {
		RequestContext owner = owner(info, "");
		create(owner, "goaltree", Maps.of("tools",
			Vectors.of(Strings.create("subgoal"), Strings.create("v/ops/covia/read"))));
		write(owner, "w/page", "a page saying " + TRIGGER);
		Blob session = open(owner);
		Job parent = chat(owner, session, "delegate read w/page");
		assertEquals(Status.COMPLETE, parent.getStatus(), "the parent acts on the failure: " + parent.getErrorMessage());
		assertShown(owner, 0);
		assertTrue(text(PROVIDER.last(owner)).contains(REASON), "it is told why: " + text(PROVIDER.last(owner)));
	}

	@Test
	public void aPersonReadsWhatWasSentAndAnAgentReadsTheNotice(TestInfo info) {
		RequestContext owner = owner(info, "");
		create(owner, "llmagent", Maps.empty());
		Blob session = open(owner);
		chat(owner, session, "please " + TRIGGER);
		chat(owner, session, "and now?");

		RequestContext self = RequestContext.ofAgent(owner.getUserDID(), AGENT);
		assertTrue(text(history(session, owner)).contains(TRIGGER), "the person's record is whole");
		String read = text(history(session, self));
		assertFalse(read.contains(TRIGGER), read);
		assertTrue(read.contains(Declined.NOTICE), read);

		AMap<AString, ACell> which = Maps.of(Fields.AGENT_ID, AGENT, Fields.SESSION_ID, session);
		AVector<ACell> messages = RT.ensureVector(RT.getIn(ok("v/ops/agent/session-read", which, owner), Fields.MESSAGES));
		ACell sent = null;
		for (ACell message : messages) if (text(message).contains(TRIGGER)) sent = message;
		assertEquals(Strings.create("cyber"), RT.getIn(sent, Fields.DECLINED, Fields.CATEGORY), text(messages));
		String projected = text(ok("v/ops/agent/session-read", which, self));
		assertFalse(projected.contains(TRIGGER), projected);
	}

	// ========== What is marked, on frames alone ==========

	private static final ModelDeclinedException DECLINE = new ModelDeclinedException(REASON, "stand-in", "stand-in-1", null);

	private static AMap<AString, ACell> turn(String role, String content) {
		return Maps.of("role", role, Fields.CONTENT, content);
	}

	private static AMap<AString, ACell> frame(ACell... turns) {
		return GoalTreeContext.appendTurns(GoalTreeContext.createFrame(""), Vectors.create(turns));
	}

	private static AMap<AString, ACell> declined(AMap<AString, ACell> frame) {
		return Declined.mark(frame, DECLINE, CVMLong.ONE);
	}

	private static String rendered(AMap<AString, ACell> frame) {
		return text(ConversationRenderer.renderFull(frame));
	}

	@Test
	public void aMarkLeavesHistoryAsItWas() {
		AMap<AString, ACell> frame = frame(turn("user", "hello"), turn("assistant", "ok"), turn("user", TRIGGER));
		AMap<AString, ACell> marked = declined(frame);
		GoalTreeContext.validateFrameUpdate(frame, marked);
		assertEquals(GoalTreeContext.history(frame), GoalTreeContext.history(marked));
		assertEquals(Vectors.of(2), RT.getIn(marked, Fields.DECLINED, 0, "entries"));
		assertSame(marked, declined(marked), "what is marked stays marked once");
	}

	@Test
	public void aVenueExchangeIsNotAnAnswer() {
		AVector<ACell> exchange = ContextAssembler.contextExchanges(
			Vectors.of(Maps.of(Fields.REF, "w/x", "pinned", true, Fields.VALUE, "v")), Strings.create("event"));
		assertEquals(2, exchange.count(), "a call and its result: " + exchange);
		AMap<AString, ACell> frame = GoalTreeContext.appendTurns(
			frame(turn("user", "hello"), turn("assistant", "ok"), turn("user", TRIGGER)), exchange);
		assertEquals(Vectors.of(2, 4), RT.getIn(declined(frame), Fields.DECLINED, 0, "entries"),
			"the message before the venue's exchange is declined, and the exchange's call keeps its place");
	}

	@Test
	public void aMarkFollowsItsMessageThroughCompaction() {
		AMap<AString, ACell> marked = declined(frame(turn("user", "hello"), turn("assistant", "ok"), turn("user", TRIGGER)));
		AMap<AString, ACell> answered = GoalTreeContext.appendTurns(marked,
			Vectors.of((ACell) turn("user", "and now?"), turn("assistant", "fine")));
		AMap<AString, ACell> compacted = GoalTreeContext.compact(answered, "said hello", null, 1).frame();
		assertTrue(text(GoalTreeContext.activeConversation(compacted)).contains(TRIGGER), "the exchange was kept");
		assertFalse(rendered(compacted).contains(TRIGGER), rendered(compacted));
		assertTrue(rendered(compacted).contains(Declined.NOTICE), rendered(compacted));
	}

	@Test
	public void aDeclinedSummaryIsNotShown() {
		AMap<AString, ACell> frame = frame(turn("user", "hello"), turn("assistant", "ok"), turn("user", "more"), turn("assistant", "done"));
		AMap<AString, ACell> compacted = GoalTreeContext.compact(frame, TRIGGER, null, 1).frame();
		AMap<AString, ACell> marked = declined(compacted);
		assertFalse(rendered(marked).contains(TRIGGER), rendered(marked));
		assertTrue(rendered(marked).contains("more"), "what was answered before it was repeated stands: " + rendered(marked));
	}

	@Test
	public void aSubgoalIsNotShownWhatItsParentHadDeclined() {
		AMap<AString, ACell> parent = declined(frame(turn("user", TRIGGER)));
		String ancestors = text(GoalTreeContext.renderAncestors(Vectors.of(parent, GoalTreeContext.createFrame("child"))));
		assertFalse(ancestors.contains(TRIGGER), ancestors);
	}
}
