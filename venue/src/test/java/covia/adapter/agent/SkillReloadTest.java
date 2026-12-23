package covia.adapter.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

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
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.api.Fields;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * A model is sent a skill once: a {@code skill_load} appends it only when the model
 * does not have it as it now reads, however it came to be loaded (SKILLS.md §5.3).
 *
 * <p>Each test counts the copies in what the stand-in model was last sent.</p>
 */
public class SkillReloadTest {

	private static final String[] RUNTIMES = {"llmagent", "goaltree"};
	private static final AString AGENT = Strings.create("helper");
	private static final String ALPHA = "w/skills/alpha";
	private static final String FIRST = "FIRST-VERSION";
	private static final String SECOND = "SECOND-VERSION";
	private static final String ALREADY = Skills.ALREADY_LOADED.formatted("alpha");
	private static final String LOAD = "call skill_load {\"name\":\"alpha\"}";

	/** Makes the tool call its newest message asks for, {@code call <tool> <arguments>}, and else answers "ok". */
	private static final class Model extends AAdapter {
		/** What each owner's agent sent, in order. */
		final Map<AString, List<AVector<ACell>>> sent = new ConcurrentHashMap<>();

		@Override public String getName() { return "caller"; }
		@Override public String getDescription() { return "A model that makes the calls it is asked for"; }

		@Override
		public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			AVector<ACell> messages = RT.ensureVector(RT.getIn(input, Fields.MESSAGES));
			List<AVector<ACell>> calls = sent.computeIfAbsent(ctx.getUserDID(), k -> new CopyOnWriteArrayList<>());
			calls.add(messages);
			String asked = null; // the newest message, until its call has a result
			for (ACell message : messages) {
				String role = String.valueOf(RT.getIn(message, "role"));
				String content = String.valueOf(RT.getIn(message, Fields.CONTENT));
				if ("tool".equals(role)) asked = null;
				else if ("user".equals(role) && content.startsWith("call ")) asked = content;
			}
			if (asked == null) return CompletableFuture.completedFuture(Maps.of("role", "assistant", Fields.CONTENT, "ok"));
			String[] call = asked.split(" ", 3);
			return CompletableFuture.completedFuture(Maps.of("role", "assistant", "toolCalls", Vectors.of(
				Maps.of("id", "call_" + calls.size(), "name", call[1], "arguments", JSON.parse(call[2])))));
		}
	}

	private static Engine engine;
	private static final Model MODEL = new Model();

	@BeforeAll static void start() {
		engine = Engine.createTemp(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true)));
		Engine.addDemoAssets(engine);
		engine.registerAdapter(MODEL);
	}

	@AfterAll static void stop() { engine.close(); }

	/** One conversation with an agent of its owner's that has the skillset {@code w/skills}. */
	private static final class Conversation {
		final RequestContext owner;
		ACell session;

		Conversation(TestInfo info, String runtime, AMap<AString, ACell> extra) {
			this(info, runtime, runtime, extra);
		}

		Conversation(TestInfo info, String name, String runtime, AMap<AString, ACell> extra) {
			owner = RequestContext.of(TestEngine.uniqueDID(info.getTestMethod().get().getName() + name));
			write("w/model", Maps.of("name", "Stand-in model", "operation", Maps.of("adapter", "caller:chat")));
			writeSkill(FIRST);
			AMap<AString, ACell> config = Maps.of(Fields.OPERATION, "v/ops/" + runtime + "/chat",
				"llmOperation", "w/model", "systemPrompt", "Be brief.", "defaultTools", false,
				Config.CAPS, JSON.parse("""
					[{"with":"w","can":"crud/read"},{"with":"w","can":"asset/read"},{"with":"w/skills","can":"skill/load"}]"""),
				"skillsets", Vectors.of(Strings.create("w/skills")),
				"tools", Vectors.of(Strings.create("subgoal"), Strings.create("context_load")));
			run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, AGENT, Fields.CONFIG, config.merge(extra)));
		}

		ACell run(String op, AMap<AString, ACell> input) {
			return engine.jobs().invokeOperation(op, input, owner).awaitResult(10_000);
		}

		void write(String path, Object value) {
			run("v/ops/covia/write", Maps.of(Fields.PATH, path, Fields.VALUE, value));
		}

		void writeSkill(String body) {
			write(ALPHA, Maps.of("description", "Alpha skill", "content", Maps.of("inline", body)));
		}

		void say(String message) {
			AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, AGENT, Fields.MESSAGE, message);
			if (session != null) input = input.assoc(Fields.SESSION_ID, session);
			session = RT.getIn(run("v/ops/agent/chat", input), Fields.SESSION_ID);
		}

		void compact() {
			run("v/ops/agent/compact-session", Maps.of(Fields.AGENT_ID, AGENT, Fields.SESSION_ID, session,
				"summary", "The skill was loaded.", "keep", 0));
		}

		List<AVector<ACell>> sent() { return MODEL.sent.get(owner.getUserDID()); }

		/** The model was last sent the skill's first and second versions this many times. */
		void assertCopies(int first, int second) {
			AVector<ACell> last = sent().get(sent().size() - 1);
			assertEquals(first, copies(last, FIRST), () -> "first version in " + last);
			assertEquals(second, copies(last, SECOND), () -> "second version in " + last);
		}

		/** The newest tool result says the skill is loaded already, under {@link #ALPHA}. */
		void assertAlreadyLoaded() {
			ACell result = null;
			for (ACell message : sent().get(sent().size() - 1)) {
				if ("tool".equals(String.valueOf(RT.getIn(message, "role")))) result = message;
			}
			String text = JSON.print(result).toString();
			assertTrue(text.contains(ALREADY), text);
		}

		ACell entry() {
			return RT.getIn(engine.getVenueState().users().user(owner.getUserDID()).agent(AGENT)
				.session((Blob) session).getRecord(), Fields.FRAMES, 0, Fields.LOADS, ALPHA);
		}
	}

	private static int copies(ACell messages, String text) {
		return JSON.print(messages).toString().split(Pattern.quote(text), -1).length - 1;
	}

	@Test
	public void aSkillTheConfigLoadsIsNotSentAgain(TestInfo info) {
		for (String runtime : RUNTIMES) aSkillTheConfigLoadsIsNotSentAgain(runtime, info);
	}

	private void aSkillTheConfigLoadsIsNotSentAgain(String runtime, TestInfo info) {
		Conversation c = new Conversation(info, runtime, Maps.of(
			Fields.LOADS, Maps.of(ALPHA, Maps.of("skill", CVMBool.TRUE))));
		c.say(LOAD);
		c.assertCopies(1, 0);
		c.assertAlreadyLoaded();

		// The conversation holds the text it began with, so an edited one is new to it
		c.writeSkill(SECOND);
		c.say(LOAD);
		c.assertCopies(1, 1);
		c.say(LOAD);
		c.assertCopies(1, 1);
		c.assertAlreadyLoaded();
	}

	@Test
	public void aNewBudgetIsRecordedWithoutSendingTheTextAgain(TestInfo info) {
		for (String runtime : RUNTIMES) aNewBudgetIsRecordedWithoutSendingTheTextAgain(runtime, info);
	}

	private void aNewBudgetIsRecordedWithoutSendingTheTextAgain(String runtime, TestInfo info) {
		Conversation c = new Conversation(info, runtime, Maps.empty());
		c.say(LOAD);
		c.say("call skill_load {\"name\":\"alpha\",\"budget\":5000}");
		c.assertCopies(1, 0);
		c.assertAlreadyLoaded();
		assertEquals(CVMLong.create(5000), RT.getIn(c.entry(), "budget"));

		c.say("call skill_load {\"name\":\"alpha\",\"volatile\":false}");
		c.assertCopies(1, 0);
		c.assertAlreadyLoaded();
		assertEquals(CVMLong.create(5000), RT.getIn(c.entry(), "budget"), "a load naming no budget leaves it");
	}

	@Test
	public void theTextCompactionPutsBackIsNotSentAgain(TestInfo info) {
		for (String runtime : RUNTIMES) theTextCompactionPutsBackIsNotSentAgain(runtime, info);
	}

	private void theTextCompactionPutsBackIsNotSentAgain(String runtime, TestInfo info) {
		Conversation c = new Conversation(info, runtime, Maps.empty());
		c.say(LOAD);
		c.writeSkill(SECOND);
		c.compact();
		c.say(LOAD);
		c.assertCopies(0, 1);
		c.assertAlreadyLoaded();
	}

	@Test
	public void anEditedSkillIsSentWhicheverAddressNamesIt(TestInfo info) {
		for (String runtime : RUNTIMES) anEditedSkillIsSentWhicheverAddressNamesIt(runtime, info);
	}

	private void anEditedSkillIsSentWhicheverAddressNamesIt(String runtime, TestInfo info) {
		Conversation c = new Conversation(info, runtime, Maps.empty());
		c.say(LOAD);
		c.writeSkill(SECOND);
		String byDID = "call skill_load {\"ref\":\"" + c.owner.getUserDID() + "/" + ALPHA + "\"}";
		c.say(byDID);
		c.assertCopies(1, 1);
		assertNotNull(c.entry(), "the skill keeps the key it was loaded under");
		c.say(byDID);
		c.assertCopies(1, 1);
		c.assertAlreadyLoaded();
	}

	/** A skill that gained a tool is a changed one, wherever the model has its text. */
	@Test
	public void aToolTheSkillGainedIsBroughtByLoadingItAgain(TestInfo info) {
		for (String runtime : RUNTIMES) {
			for (String from : new String[] {"config", "compaction", "load", "watch"}) {
				aToolTheSkillGainedIsBroughtByLoadingItAgain(runtime, from, info);
			}
		}
	}

	private void aToolTheSkillGainedIsBroughtByLoadingItAgain(String runtime, String from, TestInfo info) {
		boolean configured = "config".equals(from);
		boolean watched = "watch".equals(from);
		Conversation c = new Conversation(info, runtime + from, runtime, configured
			? Maps.of(Fields.LOADS, Maps.of(ALPHA, Maps.of("skill", CVMBool.TRUE))) : Maps.empty());
		c.say(configured ? "hello" : watched ? "call skill_load {\"name\":\"alpha\",\"volatile\":true}" : LOAD);
		if ("compaction".equals(from)) {
			c.compact();
			c.say("hello"); // the text goes back as the next context is rendered
		}
		c.write(ALPHA, Maps.of("description", "Alpha skill", "content", Maps.of("inline", FIRST),
			"skill", Maps.of("tools", Vectors.of(Strings.create("v/ops/covia/read")))));
		c.say(LOAD);
		c.write("w/note", "A-NOTE");
		c.say("call covia_read {\"path\":\"w/note\"}");
		AVector<ACell> last = c.sent().get(c.sent().size() - 1);
		assertEquals(1, copies(last, "A-NOTE"), () -> from + ": the tool answered in " + last);
		c.assertCopies(watched ? 1 : 2, 0);
		assertEquals(watched, Loads.isVolatile(c.entry()), "a watched skill stays watched");

		c.say(LOAD);
		c.assertAlreadyLoaded();
	}

	@Test
	public void aSkillTheConfigLoadsUnderTwoPathsIsSentOnce(TestInfo info) {
		Conversation c = new Conversation(info, "goaltree", Maps.of(Fields.LOADS, Maps.of(
			ALPHA, Maps.of("skill", CVMBool.TRUE), "w/skills/beta", Maps.of("skill", CVMBool.TRUE))));
		c.write("w/skills/beta", Maps.of("description", "Alpha skill", "content", Maps.of("inline", FIRST)));
		c.say(LOAD);
		c.say("call skill_load {\"name\":\"beta\"}");
		c.assertCopies(1, 0);
	}

	/** A body read from another path can change while the skill's own metadata stays. */
	@Test
	public void aBodyThatChangedWhereItIsKeptIsSent(TestInfo info) {
		for (String runtime : RUNTIMES) aBodyThatChangedWhereItIsKeptIsSent(runtime, info);
	}

	private void aBodyThatChangedWhereItIsKeptIsSent(String runtime, TestInfo info) {
		Conversation c = new Conversation(info, runtime, Maps.empty());
		c.write("w/body", Maps.of("content", Maps.of("inline", FIRST)));
		c.write(ALPHA, Maps.of("description", "Alpha skill", "content", Maps.of("ref", "w/body")));
		c.say(LOAD);
		c.assertCopies(1, 0);
		c.write("w/body", Maps.of("content", Maps.of("inline", SECOND)));
		c.say(LOAD);
		c.assertCopies(1, 1);
	}

	@Test
	public void aSubgoalIsSentWhatItsParentLoaded(TestInfo info) {
		Conversation c = new Conversation(info, "goaltree", Maps.empty());
		c.write("w/note", "A-NOTE");
		c.say(LOAD);
		c.say("call context_load {\"path\":\"w/note\"}");
		int before = c.sent().size();
		c.say("call subgoal {\"description\":" + JSON.print(Strings.create(LOAD)) + "}");
		c.assertCopies(1, 0);

		// The parent's call, the child's two and the parent's answer
		assertEquals(before + 4, c.sent().size());
		for (AVector<ACell> child : c.sent().subList(before + 1, before + 3)) {
			assertEquals(1, copies(child, FIRST), () -> "the skill in " + child);
			assertEquals(1, copies(child, "A-NOTE"), () -> "the data in " + child);
		}
		assertTrue(JSON.print(c.sent().get(before + 2)).toString().contains(ALREADY));
	}
}
