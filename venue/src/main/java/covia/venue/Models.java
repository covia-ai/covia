package covia.venue;

import java.util.Map;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.api.Fields;

/**
 * The model an agent's config names, and the profile its definition declares
 * (OPERATIONS.md, <i>The {@code model} facet</i>; MODELS.md). These are
 * functions of lattice values: the caller resolves each reference.
 */
public final class Models {

	private Models() {}

	/** Agent config: the LLM operation, a provider operation or a model definition. */
	public static final AString K_LLM_OPERATION = Strings.intern("llmOperation");
	/** Agent config: the model id to call. */
	public static final AString K_MODEL = Strings.intern("model");
	/** Agent config: the facet's shape again, layered over the operation's for this agent. */
	public static final AString K_MODEL_PROFILE = Strings.intern("modelProfile");
	/** Agent config: the endpoint to call, overriding the operation's. */
	public static final AString K_URL = Strings.intern("url");
	/** Agent config: the provider key, or an {@code s/} reference to one. */
	public static final AString K_API_KEY = Strings.intern("apiKey");
	/** Agent config: inference options for each model call, over the model's own ({@code model.options}). */
	public static final AString K_MODEL_OPTIONS = Strings.intern("modelOptions");
	/** Agent config: provider-native request options, passed through as they are. */
	public static final AString K_PROVIDER_OPTIONS = Strings.intern("providerOptions");

	/**
	 * Agent config keys that qualify the LLM operation they were written for:
	 * the model id, endpoint and key it calls, its provider's native options,
	 * and the profile of the model it serves. Keys that describe the agent's
	 * use of a model ({@code maxTokens}, {@code temperature}, {@code cache},
	 * {@code modelOptions}) are not among them.
	 */
	private static final AString[] OPERATION_QUALIFIERS = {
		K_MODEL, K_URL, K_API_KEY, K_PROVIDER_OPTIONS, K_MODEL_PROFILE };

	/** Agent config keys that set up the model a cycle runs on: its operation, and what qualifies it or its use. */
	public static final java.util.List<AString> MODEL_KEYS = java.util.List.of(
		K_LLM_OPERATION, K_MODEL, K_URL, K_API_KEY, K_MODEL_OPTIONS, K_MODEL_PROFILE, K_PROVIDER_OPTIONS);

	/** Whether {@code config} sets any of the {@link #MODEL_KEYS}. */
	public static boolean setsModel(AMap<AString, ACell> config) {
		if (config == null) return false;
		for (AString key : MODEL_KEYS) if (config.containsKey(key)) return true;
		return false;
	}

	/** A venue's default LLM operation when its config sets none ({@link Config#getDefaultLlmOperation()}). */
	public static final AString DEFAULT_LLM_OPERATION = Strings.intern("v/models/anthropic/claude-sonnet-5-5");

	/** The {@code model} facet key on an LLM operation asset. */
	public static final AString K_MODEL_FACET = Strings.intern("model");
	/** Canonical model id on a model-operation asset. */
	public static final AString K_MODEL_ID = Strings.intern("id");
	/** Provider operation reference on a model-operation asset. */
	public static final AString K_MODEL_PROVIDER = Strings.intern("provider");
	private static final AString K_MODEL_TAGS = Strings.intern("tags");
	private static final AString K_MODEL_RECOMMENDED = Strings.intern("recommended");
	/** Provider-specific rendering hints, inside the {@code model} facet. */
	public static final AString K_OPTIONS = Strings.intern("options");
	/** Per-model overrides inside the {@code model} facet, keyed by model id. */
	public static final AString K_BY_MODEL = Strings.intern("byModel");
	/** Model option: {@code false} declares a model that cannot call tools. */
	public static final AString OPT_TOOL_CALLING = Strings.intern("toolCalling");

	/** @deprecated misses the venue's default: use {@link #llmOperation(AMap, AString)} */
	@Deprecated(forRemoval = true)
	public static AString llmOperation(AMap<AString, ACell> config) {
		return llmOperation(config, DEFAULT_LLM_OPERATION);
	}

	/** The LLM operation {@code config} names, or the venue's default. */
	public static AString llmOperation(AMap<AString, ACell> config, AString venueDefault) {
		AString op = (config == null) ? null : RT.ensureString(config.get(K_LLM_OPERATION));
		return (op != null) ? op : venueDefault;
	}

	/**
	 * What of {@code config} still applies under {@code overrides}, a layer
	 * merged over it such as a session's own settings. A layer that names a
	 * different LLM operation replaces the model the config set up, so the
	 * config's {@link #OPERATION_QUALIFIERS} do not carry over to it: a model
	 * id, endpoint or key written for one provider would be wrong for another,
	 * and a layer that can only add to the config could not clear them. A layer
	 * that names the same operation, or only a {@code model}, keeps them all.
	 * Returns {@code config} itself when nothing is dropped.
	 *
	 * @param venueDefault the operation a config that names none runs on
	 */
	public static AMap<AString, ACell> inheritedBy(AMap<AString, ACell> config, AMap<AString, ACell> overrides,
			AString venueDefault) {
		if (config == null || overrides == null) return config;
		AString op = RT.ensureString(overrides.get(K_LLM_OPERATION));
		if (op == null || op.equals(llmOperation(config, venueDefault))) return config;
		for (AString key : OPERATION_QUALIFIERS) config = config.dissoc(key);
		return config;
	}

	/** Whether {@code config} says itself where its model calls go: the operation, its endpoint or its key. */
	public static boolean namesRoute(AMap<AString, ACell> config) {
		return config != null
			&& (config.get(K_LLM_OPERATION) != null || config.get(K_URL) != null || config.get(K_API_KEY) != null);
	}

	/**
	 * The model settings an agent with {@code config} passes on to the agents
	 * it controls that name no route of their own ({@link #namesRoute}): all of
	 * {@link #MODEL_KEYS}, or none when it names no operation or its key is
	 * written out rather than a reference, which stays in its own config.
	 */
	public static AMap<AString, ACell> passedOn(AMap<AString, ACell> config) {
		AMap<AString, ACell> out = Maps.empty();
		if (config == null || config.get(K_LLM_OPERATION) == null) return out;
		ACell key = config.get(K_API_KEY);
		if (key != null && !Engine.isSecretRef(key.toString())) return out;
		for (AString k : MODEL_KEYS) {
			ACell v = config.get(k);
			if (v != null) out = out.assoc(k, v);
		}
		return out;
	}

	/**
	 * The {@code model} facet on an LLM operation asset (e.g.
	 * {@code v/ops/langchain/anthropic}), or an empty map when absent or
	 * malformed — discovery must answer even for a broken asset.
	 *
	 * <p>The facet declares, as data on the asset rather than branches in
	 * code, facts about the model that change how a prompt is shaped and sized
	 * for it: {@code options} (rendering hints, among them
	 * {@link #OPT_TOOL_CALLING}), {@code budget.bytes} (the context size
	 * appropriate for the model, in bytes of UTF-8), and {@code byModel.<id>}
	 * (the same shape again for one model id, layered over the provider level
	 * by {@link #modelProfile}).</p>
	 *
	 * <p>An absent facet means the OpenAI-compatible norm, so a provider only
	 * declares what differs. Every map is open — unknown keys are ignored, so a
	 * newer asset stays readable by an older venue.</p>
	 */
	@SuppressWarnings("unchecked")
	public static AMap<AString, ACell> modelFacet(AMap<AString, ACell> meta) {
		ACell facet = (meta != null) ? meta.get(K_MODEL_FACET) : null;
		return (facet instanceof AMap) ? (AMap<AString, ACell>) facet : Maps.empty();
	}

	/**
	 * The facet resolved for one model: the provider level with that model's
	 * {@code byModel} entry layered over it, one key deep — {@code options}
	 * and {@code budget} merge key-wise, so an override states only what it
	 * changes. {@code byModel} itself is dropped from the result. A null or
	 * unknown model id yields the provider level.
	 */
	@SuppressWarnings("unchecked")
	public static AMap<AString, ACell> modelProfile(AMap<AString, ACell> meta, AString modelId) {
		AMap<AString, ACell> facet = modelFacet(meta);
		ACell byModel = facet.get(K_BY_MODEL);
		AMap<AString, ACell> profile = facet.dissoc(K_BY_MODEL);
		if (modelId == null || !(byModel instanceof AMap)) return profile;
		return layer(profile, RT.ensureMap(((AMap<AString, ACell>) byModel).get(modelId)));
	}

	/**
	 * The facet resolved for one model and one agent: the provider level, the
	 * model's {@code byModel} entry, then the agent's {@code config.modelProfile}
	 * — each layered one key deep, stating only what it changes. An agent
	 * override speaks to assembly ({@code options.toolCalling},
	 * {@code options.labels}, {@code options.lateToolResults},
	 * {@code budget.bytes}); the provider edge reads the operation's own facet.
	 */
	public static AMap<AString, ACell> modelProfile(AMap<AString, ACell> meta, AString modelId,
			AMap<AString, ACell> config) {
		return layer(modelProfile(meta, modelId),
			RT.ensureMap(config != null ? config.get(K_MODEL_PROFILE) : null));
	}

	/**
	 * Facet key: inputs that calls with this model cannot take, each with the
	 * reason. A call that gives one is refused before it is sent.
	 */
	public static final AString K_UNSUPPORTED = Strings.intern("unsupported");

	/**
	 * Facet key: inputs the provider refuses for some values or models, each
	 * with the reason. They are sent, and whoever configures one is told.
	 */
	public static final AString K_MAY_REFUSE = Strings.intern("mayRefuse");

	/** An input a model call cannot take: its name and the reason. */
	public static final String INPUT_UNSUPPORTED = "'%s' is not supported: %s";

	/** Why a call with {@code input} cannot be made by this profile, naming the first such input, or null when it can. */
	public static String unsupported(AMap<AString, ACell> profile, ACell input) {
		Map<AString, AString> found = declaredFor(profile, K_UNSUPPORTED, input);
		for (Map.Entry<AString, AString> e : found.entrySet()) return INPUT_UNSUPPORTED.formatted(e.getKey(), e.getValue());
		return null;
	}

	/** The inputs {@code input} gives that the profile lists under {@code key}, each with its reason. */
	public static Map<AString, AString> declaredFor(AMap<AString, ACell> profile, AString key, ACell input) {
		Map<AString, AString> found = new java.util.TreeMap<>();
		AMap<AString, ACell> declared = RT.ensureMap(profile.get(key));
		if (declared == null) return found;
		for (Map.Entry<AString, ACell> e : declared.entrySet()) {
			// A reason of null takes back what a wider profile declared
			if (e.getValue() instanceof AString reason && RT.getIn(input, e.getKey()) != null) found.put(e.getKey(), reason);
		}
		return found;
	}

	/** Whether a resolved profile allows tool calling: {@code options.toolCalling}, true unless declared false. */
	public static boolean toolCalling(AMap<AString, ACell> profile) {
		return !CVMBool.FALSE.equals(RT.getIn(profile, K_OPTIONS, OPT_TOOL_CALLING));
	}

	/**
	 * A selected provider or model operation reduced to the data its calls and
	 * an agent's context are built from: the model id in effect, the profile
	 * the provider edge reads, and that profile with the agent's own
	 * {@code config.modelProfile} over it.
	 */
	public record Resolved(AString modelId, AMap<AString, ACell> executionProfile,
			AMap<AString, ACell> assemblyProfile) {}

	/**
	 * Resolves a selected provider or model operation. A caller-supplied
	 * {@code requestedModel} wins over the operation's defaults; a model
	 * definition contributes its own facet only while its id remains the one in
	 * effect.
	 *
	 * @param selected The selected operation's metadata
	 * @param lookup The operation metadata a reference names, or null when it names none
	 * @return The resolution, or null when the provider a model definition names does not resolve
	 */
	public static Resolved resolve(AMap<AString, ACell> selected, AString requestedModel,
			AMap<AString, ACell> config, Function<AString, AMap<AString, ACell>> lookup) {
		AMap<AString, ACell> selectedFacet = modelFacet(selected);
		AString selectedId = RT.ensureString(selectedFacet.get(K_MODEL_ID));
		AString modelId = (requestedModel != null) ? requestedModel : declaredModelDefault(selected);
		if (modelId == null) modelId = selectedId;

		AMap<AString, ACell> provider = selected;
		AString providerRef = providerRef(selected);
		if (providerRef != null) {
			provider = lookup.apply(providerRef);
			if (provider == null) return null;
		}

		AMap<AString, ACell> execution = modelProfile(provider, modelId);
		if (selectedId != null && selectedId.equals(modelId)) {
			execution = layer(execution, modelDefinitionProfile(selectedFacet));
		}
		AMap<AString, ACell> assembly = layer(execution,
			RT.ensureMap(config != null ? config.get(K_MODEL_PROFILE) : null));
		return new Resolved(modelId, execution, assembly);
	}

	/** The provider operation a model definition names, or null for a provider operation itself. */
	public static AString providerRef(AMap<AString, ACell> selected) {
		return RT.ensureString(modelFacet(selected).get(K_MODEL_PROVIDER));
	}

	/** Operation default first, legacy schema default second. */
	private static AString declaredModelDefault(AMap<AString, ACell> meta) {
		AString model = RT.ensureString(RT.getIn(meta, Fields.OPERATION, Fields.DEFAULT, K_MODEL));
		if (model != null) return model;
		return RT.ensureString(RT.getIn(meta, Fields.OPERATION, Fields.INPUT,
			Fields.PROPERTIES, K_MODEL, Fields.DEFAULT));
	}

	/** Removes discovery/identity fields from a model asset's executable profile. */
	private static AMap<AString, ACell> modelDefinitionProfile(AMap<AString, ACell> facet) {
		return facet.dissoc(K_MODEL_ID)
			.dissoc(K_MODEL_PROVIDER)
			.dissoc(K_MODEL_TAGS)
			.dissoc(Fields.DEFAULT)
			.dissoc(K_MODEL_RECOMMENDED);
	}

	/** {@code override} over {@code base}, one key deep: maps merge key-wise, anything else replaces. */
	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> layer(AMap<AString, ACell> base, AMap<AString, ACell> override) {
		if (override == null) return base;
		AMap<AString, ACell> profile = base;
		for (Map.Entry<AString, ACell> e : override.entrySet()) {
			AString key = e.getKey();
			ACell value = e.getValue();
			ACell under = profile.get(key);
			if (under instanceof AMap && value instanceof AMap) {
				AMap<AString, ACell> merged = (AMap<AString, ACell>) under;
				for (Map.Entry<AString, ACell> inner : ((AMap<AString, ACell>) value).entrySet()) {
					merged = merged.assoc(inner.getKey(), inner.getValue());
				}
				value = merged;
			}
			profile = profile.assoc(key, value);
		}
		return profile;
	}
}
