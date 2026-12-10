package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.adapter.agent.Skills;
import covia.adapter.agent.Skills.ResolvedSkill;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * The module's skill family (SKILLS.md): each skill resolves with a body and
 * declares operations that exist, and the entry skill, which general agents
 * see in {@code v/skills/root}, opens the rest. The same guards as the venue
 * library's {@code SkillsLibraryTest}.
 */
class KubernetesSkillsTest {

	private static final RequestContext CTX = RequestContext.of(Strings.create("did:test:kubernetes:skills"));
	/** Index characters per skill, as the venue library allows its own. */
	private static final int INDEX_BUDGET = 170;

	private static Engine engine;

	@BeforeAll
	static void boot() {
		engine = Engine.createTemp(Maps.of());
		engine.registerAdapter(new KubernetesAdapter());
		// Publishes the catalog, the skills among it
		Engine.addDemoAssets(engine);
	}

	@AfterAll
	static void shutdown() {
		engine.close();
	}

	private static ResolvedSkill skill(String path) {
		return Skills.resolveRef(engine, CTX, Strings.create(path));
	}

	@Test
	void everySkillHasABodyAndToolsThatResolve() {
		for (String name : KubernetesAdapter.SKILLS) {
			ResolvedSkill s = skill("v/skills/" + KubernetesAdapter.SKILLSET + "/" + name);
			assertNotNull(s, name);
			assertEquals(name, s.name());
			assertFalse(s.description().isBlank(), name);
			assertNotNull(s.body(), name + " must ship a body");
			assertTrue(s.body().length() > 200, name + " body should be substantive");
			AVector<ACell> tools = s.toolOps();
			assertTrue(tools.count() > 0, name + " should declare the operations it teaches");
			for (long i = 0; i < tools.count(); i++) {
				AString op = RT.ensureString(tools.get(i));
				assertNotNull(engine.resolveAsset(op, CTX), name + " declares an operation that does not resolve: " + op);
			}
		}
	}

	@Test
	void theEntrySkillOpensTheFamily() {
		ResolvedSkill root = skill("v/skills/root/kubernetes");
		ResolvedSkill entry = skill("v/skills/" + KubernetesAdapter.SKILLSET + "/kubernetes");
		assertEquals(entry.id(), root.id(), "the root mirror is the same asset, so an agent sees one skill");

		String index = Skills.renderIndex(engine, CTX, Skills.SkillSources.ofSkillsets(root.skillsets()), null, true);
		assertNotNull(index);
		for (String name : KubernetesAdapter.SKILLS) {
			assertTrue(index.contains("- " + name + " — "), "loading the entry skill should make " + name + " discoverable:\n" + index);
		}
		assertFalse(index.contains("INVALID") || index.contains("unavailable"), index);
		assertTrue(index.length() < KubernetesAdapter.SKILLS.size() * INDEX_BUDGET, "the family's index should stay compact:\n" + index);
	}
}
