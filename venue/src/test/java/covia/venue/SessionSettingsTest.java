package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;

/**
 * A session's own settings over its agent's config ({@link Session#effectiveConfig}):
 * each setting the session carries stands for the agent's, every other applies
 * as it is, and a session without settings runs on the agent's config itself.
 */
public class SessionSettingsTest {

	private static final AMap<AString, ACell> AGENT = Maps.of(
		Fields.OPERATION, "v/test/ops/echo", Fields.ACCEPTS, "anyone");

	@Test
	public void sessionSettingsStandForTheAgentsAndRemovingOneRestoresIt() {
		AMap<AString, ACell> bare = Session.newSession(Strings.create("did:key:zStarter"), null, null, CVMLong.ZERO);
		assertNull(Session.config(bare));
		assertSame(AGENT, Session.effectiveConfig(AGENT, bare, Models.DEFAULT_LLM_OPERATION), "no settings: the agent's config itself");

		AMap<AString, ACell> own = Session.newSession(null, null, Maps.of(Fields.ACCEPTS, "owner"), CVMLong.ZERO);
		AMap<AString, ACell> effective = Session.effectiveConfig(AGENT, own, Models.DEFAULT_LLM_OPERATION);
		assertEquals(Strings.create("owner"), effective.get(Fields.ACCEPTS));
		assertEquals(AGENT.get(Fields.OPERATION), effective.get(Fields.OPERATION));

		AMap<AString, ACell> removed = new SettingsChange(Maps.empty(), java.util.List.of(Fields.ACCEPTS)).applyTo(Session.config(own));
		assertTrue(removed.isEmpty(), "removing a setting lets the agent's apply again");
		assertEquals(Maps.of(Fields.ACCEPTS, "venue"),
			new SettingsChange(Maps.of(Fields.ACCEPTS, "venue"), java.util.List.of()).applyTo(Session.config(own)));
		assertEquals(SettingsChange.NULL_SETTING.formatted(Fields.ACCEPTS),
			Session.settingsProblem(Maps.of(Fields.ACCEPTS, null), "sessionConfig"), "null is not a setting's value");
	}
}
