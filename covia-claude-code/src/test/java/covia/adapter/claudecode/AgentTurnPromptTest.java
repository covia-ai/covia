package covia.adapter.claudecode;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.remote.ARemoteAgentAdapter;
import covia.api.Fields;
import covia.exception.UnsupportedException;

/**
 * An agent's turn reaches Claude Code as one {@code run} whose prompt is the
 * turn's text, after the venue's line naming who sent it when there is one.
 */
public class AgentTurnPromptTest {

	private static final ClaudeCodeAdapter ADAPTER = new ClaudeCodeAdapter();
	private static final AMap<AString, ACell> DEFINITION = Maps.of(Fields.ADAPTER, ClaudeCodeAdapter.NAME,
		ClaudeCodeAdapter.K_PROJECT, "alpha");
	private static final String LINE = "[From user did:key:z6Mk-sender directly]";

	@Test void promptIsTheTurnsTextAfterTheVenuesLine() {
		var invocation = ADAPTER.agentInvocation("chat", DEFINITION, Strings.create("hello"), LINE, Strings.create("session-1"));
		assertEquals("run", invocation.operation());
		assertEquals(Strings.create(LINE + ClaudeCodeAdapter.FROM_SEPARATOR + "hello"),
			RT.getIn(invocation.input(), ClaudeCodeAdapter.K_PROMPT));
		assertEquals(Strings.create("session-1"), RT.getIn(invocation.input(), ClaudeCodeAdapter.K_SESSION));
		assertEquals(Strings.create("alpha"), RT.getIn(invocation.input(), ClaudeCodeAdapter.K_PROJECT));
		assertNull(RT.getIn(invocation.input(), Fields.ADAPTER));
	}

	@Test void withoutALineThePromptIsTheTextAsItCame() {
		AString text = Strings.create("hello");
		assertSame(text, RT.getIn(ADAPTER.agentInvocation("request", DEFINITION, text, null, null).input(),
			ClaudeCodeAdapter.K_PROMPT));
		AMap<AString, ACell> structured = Maps.of("task", "review");
		assertEquals(Strings.create(JSON.toString(structured)),
			RT.getIn(ADAPTER.agentInvocation("request", DEFINITION, structured, null, null).input(), ClaudeCodeAdapter.K_PROMPT));
		assertEquals(Strings.create(LINE + ClaudeCodeAdapter.FROM_SEPARATOR + JSON.toString(structured)),
			RT.getIn(ADAPTER.agentInvocation("request", DEFINITION, structured, LINE, null).input(), ClaudeCodeAdapter.K_PROMPT));
	}

	@Test void otherAgentOperationsAreUnsupported() {
		UnsupportedException e = assertThrows(UnsupportedException.class,
			() -> ADAPTER.agentInvocation("trigger", DEFINITION, Strings.create("x"), LINE, null));
		assertEquals(ARemoteAgentAdapter.UNSUPPORTED_AGENT_OPERATION + "trigger", e.getMessage());
	}
}
