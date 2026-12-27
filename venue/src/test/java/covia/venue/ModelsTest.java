package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;

/** The profile a model operation resolves to, through whatever looks up its references. */
public class ModelsTest {

	private static final AString PROVIDER = Strings.create("v/ops/provider");
	private static final AString TINY = Strings.create("o/models/tiny");

	private static AMap<AString, ACell> meta(Object... facet) {
		return Maps.of("operation", Maps.of("adapter", "test:llm"), "model", Maps.of(facet));
	}

	/** A provider whose model "small" cannot call tools, and a definition of "tiny" over it that says the same. */
	private static final Map<AString, AMap<AString, ACell>> CATALOG = Map.of(
		PROVIDER, meta("options", Maps.of("labels", "xml"),
			"byModel", Maps.of("small", Maps.of("options", Maps.of("toolCalling", CVMBool.FALSE)))),
		TINY, meta("id", "tiny", "provider", PROVIDER, "options", Maps.of("toolCalling", CVMBool.FALSE)));

	private static AMap<AString, ACell> profile(AMap<AString, ACell> config) {
		return profile(config, CATALOG::get);
	}

	/** The profile an agent with {@code config} is assembled to, its references looked up by {@code lookup}. */
	private static AMap<AString, ACell> profile(AMap<AString, ACell> config,
			java.util.function.Function<AString, AMap<AString, ACell>> lookup) {
		AMap<AString, ACell> selected = lookup.apply(Models.llmOperation(config, Models.DEFAULT_LLM_OPERATION));
		if (selected == null) return null;
		Models.Resolved model = Models.resolve(selected, RT.ensureString(config.get(Models.K_MODEL)), config, lookup);
		return (model == null) ? null : model.assemblyProfile();
	}

	/** A model the provider has no entry for takes that of the closest family its id starts with. */
	@Test
	public void testAModelWithNoEntryTakesItsFamilys() {
		AMap<AString, ACell> provider = meta("options", Maps.of("labels", "xml"),
			"byModel", Maps.of("m-2-plain", Maps.empty()),
			"byFamily", Maps.of("m-", Maps.of("options", Maps.of("api", "new")),
				"m-1", Maps.empty(),
				"m-1-late", Maps.of("options", Maps.of("api", "late"))));
		AMap<AString, ACell> provided = Maps.of("options", Maps.of("labels", "xml"));
		assertEquals(Maps.of("options", Maps.of("labels", "xml", "api", "new")),
			Models.modelProfile(provider, Strings.create("m-2")), "over the provider's options");
		assertEquals(Maps.of("options", Maps.of("labels", "xml", "api", "late")),
			Models.modelProfile(provider, Strings.create("m-1-later")), "the longest start wins");
		assertEquals(provided, Models.modelProfile(provider, Strings.create("m-1-early")), "even when it adds nothing");
		assertEquals(provided, Models.modelProfile(provider, Strings.create("m-2-plain")), "its own entry, though empty, is all");
		assertEquals(provided, Models.modelProfile(provider, Strings.create("other-m-2")), "in no family");
		assertEquals(provided, Models.modelProfile(provider, null));
	}

	@Test
	public void testLlmOperationDefaultsWhenTheConfigNamesNone() {
		assertEquals(Strings.create("v/ops/langchain/ollama"),
			Models.llmOperation(Maps.of(Models.K_LLM_OPERATION, "v/ops/langchain/ollama"), PROVIDER));
		assertEquals(PROVIDER, Models.llmOperation(Maps.of(Models.K_MODEL, "gpt-4o"), PROVIDER));
		assertEquals(PROVIDER, Models.llmOperation(null, PROVIDER));
	}

	/** An agent set up for one provider: its model, endpoint, key, native options and profile, and how it uses them. */
	private static final AMap<AString, ACell> OPENAI_AGENT = Maps.of(
		Models.K_LLM_OPERATION, "v/ops/langchain/openai", Models.K_MODEL, "gpt-5.6-terra",
		Models.K_URL, "https://proxy.example/v1", Models.K_API_KEY, "s/PROXY_KEY",
		Models.K_PROVIDER_OPTIONS, Maps.of("store", CVMBool.FALSE),
		Models.K_MODEL_PROFILE, Maps.of("budget", Maps.of("bytes", 100000)),
		"maxTokens", 4000, "temperature", 0.2, "systemPrompt", "Be brief");

	@Test
	public void testAnotherOperationInheritsOnlyTheUseOfAModel() {
		AMap<AString, ACell> inherited = Models.inheritedBy(OPENAI_AGENT,
			Maps.of(Models.K_LLM_OPERATION, "v/models/anthropic/claude-opus-5-5"), PROVIDER);
		assertEquals(OPENAI_AGENT.dissoc(Models.K_MODEL).dissoc(Models.K_URL).dissoc(Models.K_API_KEY)
			.dissoc(Models.K_PROVIDER_OPTIONS).dissoc(Models.K_MODEL_PROFILE), inherited);
	}

	@Test
	public void testTheSameOperationOrAModelAloneInheritsEverything() {
		assertSame(OPENAI_AGENT, Models.inheritedBy(OPENAI_AGENT, Maps.of(Models.K_MODEL, "gpt-5.4-mini"), PROVIDER));
		assertSame(OPENAI_AGENT, Models.inheritedBy(OPENAI_AGENT,
			Maps.of(Models.K_LLM_OPERATION, "v/ops/langchain/openai", Models.K_MODEL, "gpt-5.4-mini"), PROVIDER));
		assertSame(OPENAI_AGENT, Models.inheritedBy(OPENAI_AGENT, Maps.of("temperature", 0.9), PROVIDER));
		assertSame(OPENAI_AGENT, Models.inheritedBy(OPENAI_AGENT, null, PROVIDER));
	}

	@Test
	public void testAnAgentPassesOnItsModelButNeverAWrittenOutKey() {
		AMap<AString, ACell> byReference = OPENAI_AGENT.assoc(Models.K_API_KEY, Strings.create("s/OPENAI_API_KEY"));
		AMap<AString, ACell> passed = Models.passedOn(byReference);
		assertEquals(byReference.get(Models.K_LLM_OPERATION), passed.get(Models.K_LLM_OPERATION));
		assertEquals(byReference.get(Models.K_API_KEY), passed.get(Models.K_API_KEY));
		assertNull(passed.get(Strings.create("systemPrompt")), "only the model");
		assertEquals(Maps.empty(), Models.passedOn(OPENAI_AGENT.assoc(Models.K_API_KEY, Strings.create("a-written-out-key"))));
		assertEquals(Maps.empty(), Models.passedOn(Maps.of(Models.K_MODEL, "claude-opus-5-5")), "no operation, no model of its own");
	}

	/** An address or a key of the agent's own keeps the controller's from being sent there. */
	@Test
	public void testNamingWhereCallsGoIsNamingARoute() {
		assertTrue(Models.namesRoute(Maps.of(Models.K_LLM_OPERATION, PROVIDER)));
		assertTrue(Models.namesRoute(Maps.of(Models.K_URL, "https://example.com")));
		assertTrue(Models.namesRoute(Maps.of(Models.K_API_KEY, "s/KEY")));
		assertFalse(Models.namesRoute(Maps.of(Models.K_MODEL, "claude-opus-5-5")));
		assertFalse(Models.namesRoute(null));
	}

	@Test
	public void testAnAgentOnTheDefaultOperationComparesWithTheDefault() {
		AMap<AString, ACell> onDefault = Maps.of(Models.K_MODEL, "claude-opus-5-5");
		assertSame(onDefault, Models.inheritedBy(onDefault,
			Maps.of(Models.K_LLM_OPERATION, PROVIDER), PROVIDER));
		assertEquals(Maps.empty(), Models.inheritedBy(onDefault,
			Maps.of(Models.K_LLM_OPERATION, "v/ops/langchain/openai"), PROVIDER));
	}

	@Test
	public void testProfileLayersProviderModelDefinitionAndAgent() {
		AMap<AString, ACell> provider = profile(Maps.of(Models.K_LLM_OPERATION, PROVIDER));
		assertTrue(Models.toolCalling(provider));
		assertEquals(Strings.create("xml"), RT.getIn(provider, Models.K_OPTIONS, "labels"));

		AMap<AString, ACell> small = profile(Maps.of(Models.K_LLM_OPERATION, PROVIDER, Models.K_MODEL, "small"));
		assertFalse(Models.toolCalling(small), "the model's entry in the provider");
		assertEquals(Strings.create("xml"), RT.getIn(small, Models.K_OPTIONS, "labels"), "what it does not state survives");

		AMap<AString, ACell> tiny = profile(Maps.of(Models.K_LLM_OPERATION, TINY));
		assertFalse(Models.toolCalling(tiny), "the model definition, over its provider");
		assertNull(tiny.get(Models.K_MODEL_ID), "a definition's identity is not part of the profile");

		AMap<AString, ACell> other = profile(Maps.of(Models.K_LLM_OPERATION, TINY, Models.K_MODEL, "large"));
		assertTrue(Models.toolCalling(other), "a definition speaks only for its own model");

		AMap<AString, ACell> agent = profile(Maps.of(Models.K_LLM_OPERATION, TINY,
			Models.K_MODEL_PROFILE, Maps.of("options", Maps.of("toolCalling", CVMBool.TRUE))));
		assertTrue(Models.toolCalling(agent), "the agent's own profile is layered last");
	}

	@Test
	public void testNoProfileWhenAReferenceDoesNotResolve() {
		assertNull(profile(Maps.of(Models.K_LLM_OPERATION, "v/ops/missing")));
		assertNull(profile(Maps.empty()), "the default model is not in this catalogue");
		assertNull(profile(Maps.of(Models.K_LLM_OPERATION, TINY), ref -> TINY.equals(ref) ? CATALOG.get(TINY) : null),
			"a definition whose provider does not resolve");
	}
}
