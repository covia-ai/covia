package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.Constants;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Context;
import convex.core.cvm.Migrations;
import convex.core.cvm.State;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.lang.Reader;
import covia.adapter.agent.Skills;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/** The Convex skills: how they open one another, and that the examples in them run. */
class ConvexSkillsTest {

	private static final String FAMILY = "v/skills/convex";
	private static final Pattern EXAMPLE = Pattern.compile("```clojure\\n(.*?)```", Pattern.DOTALL);

	private final Engine engine = TestEngine.ENGINE;
	private RequestContext ctx;

	@BeforeEach void setup(TestInfo info) {
		ctx = RequestContext.of(TestEngine.uniqueDID(info));
	}

	private Skills.ResolvedSkill skill(String path) {
		return Skills.resolveRef(engine, ctx, Strings.create(path));
	}

	private AMap<AString, ACell> family() {
		return RT.ensureMap(engine.resolvePath(Strings.create(FAMILY), ctx));
	}

	/** An agent finds convex among its first skills, and convex says when to load each of the others. */
	@Test void entryPointOpensTheFamily() {
		Skills.ResolvedSkill entry = skill("v/skills/root/convex");
		assertEquals(skill(FAMILY + "/convex").id(), entry.id());
		assertEquals(Vectors.of(Strings.create(FAMILY)), entry.skillsets());
		for (AString name : family().getKeys()) {
			assertTrue(entry.name().equals(name.toString()) || entry.body().contains("- " + name + ":"),
				"the entry point says when to load " + name);
		}
		assertTrue(skill(FAMILY + "/convex-contracts").skills().contains(Strings.create(FAMILY + "/convex-trust")));
	}

	/** Only the entry point can sign; what explains a subject brings nothing that changes the network. */
	@Test void referenceSkillsOnlyRead() {
		for (AString name : family().getKeys()) {
			if (List.of("convex", "convex-peer").contains(name.toString())) continue;
			Skills.ResolvedSkill s = skill(FAMILY + "/" + name);
			for (long i = 0; i < s.toolOps().count(); i++) {
				ACell meta = engine.resolveAsset(RT.ensureString(s.toolOps().get(i)), ctx).meta();
				assertEquals(CVMBool.TRUE, RT.getIn(meta, "operation", "readOnly"), name + ": " + s.toolOps().get(i));
			}
		}
	}

	/** Each block of source runs, on a network at genesis and on one with every upgrade. */
	@Test void examplesRun() {
		AccountKey key = AKeyPair.createSeeded(1).getAccountKey();
		State genesis = Init.createState(key, List.of(key));
		State upgraded = Migrations.applyAll(genesis);
		assertTrue(upgraded.getProtocolVersion() > genesis.getProtocolVersion());
		int examples = 0;
		for (AString name : family().getKeys()) {
			Matcher block = EXAMPLE.matcher(skill(FAMILY + "/" + name).body());
			while (block.find()) {
				examples++;
				for (State state : List.of(genesis, upgraded)) {
					Context context = Context.create(state, Init.GENESIS_ADDRESS, Constants.MAX_TRANSACTION_JUICE);
					for (ACell form : Reader.readAll(block.group(1))) {
						context = context.run(form);
						assertFalse(context.isExceptional(), () -> name + ": " + form);
					}
				}
			}
		}
		assertTrue(examples > 0);
	}
}
