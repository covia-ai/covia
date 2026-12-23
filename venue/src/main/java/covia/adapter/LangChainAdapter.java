package covia.adapter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.util.JSON;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.agent.AbstractLLMAdapter;
import covia.adapter.agent.ToolCallIds;
import covia.api.Fields;
import covia.adapter.agent.CannotContinueException;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.CoviaException;
import covia.exception.InvalidInputException;
import covia.exception.ModelDeclinedException;
import covia.exception.NotFoundException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Asset;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.Models;
import covia.venue.RequestContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.anthropic.AnthropicChatResponseMetadata;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.anthropic.AnthropicChatRequestParameters;
import dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import dev.langchain4j.model.ollama.OllamaModelCard;
import dev.langchain4j.model.ollama.OllamaModels;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;

/**
 * LLM adapter providing level 3 (single LLM call) operations.
 *
 * <h3>Messages-based input (used by agent loop)</h3>
 * <p>When input contains a {@code messages} array, each entry is a message map:</p>
 * <ul>
 *   <li>{@code {role: "system"|"user", content: "..."}}</li>
 *   <li>{@code {role: "assistant", content: "...", toolCalls?: [{id, name, arguments: {...}}], providerState?}}</li>
 *   <li>{@code {role: "tool", id: "...", name: "...", content: "...", isError?: boolean}}</li>
 * </ul>
 *
 * <p>Optional {@code tools} array defines available tools:</p>
 * <pre>{@code [{name: "search", description: "...", parameters: {type: "object", properties: {...}}}]}</pre>
 *
 * <p>Output is an assistant message map:</p>
 * <pre>{@code {role: "assistant", content: "Hello!", toolCalls?: [{id, name, arguments: {...}}]}}</pre>
 * <p>Tool arguments are structured ACell values in Covia messages. JSON-text
 * argument formats used by some providers are converted only at this adapter
 * boundary.</p>
 *
 * <h3>Legacy prompt-based input</h3>
 * <p>When input contains {@code prompt} (string), returns {@code {response: "...", think?: "..."}}.</p>
 */
public class LangChainAdapter extends AAdapter {

	private static final Logger log = LoggerFactory.getLogger(LangChainAdapter.class);

	/** How long a connection to a provider may take to open. Once it is open the
	 *  venue sets no limit: how long to wait for a reply is the caller's to say. */
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

	/** What a person reads of a model call at work: the job's progress line. */
	public static final String MODEL_WORKING = "The model is working on its reply";

	private static final AString DEFAULT_PROMPT = Strings.create("Say hello in an entertaining way and remind the user that then need to provide a 'prompt' string input");
	private static final AString DEFAULT_SYSTEM_PROMPT = Strings.create("You are an AI agent for the Covia platform. Give concise, clear and accurate responses to any user message you receive.");

	// Message field keys
	static final AString K_SOURCE     = Strings.intern("source");
	static final AString K_MEDIA_TYPE = Strings.intern("mediaType");
	static final AString K_DATA       = Strings.intern("data");
	static final AString V_IMAGE      = Strings.intern("image");
	static final AString V_BASE64     = Strings.intern("base64");
	static final AString K_MESSAGES   = Strings.intern("messages");
	static final AString K_TOOLS      = Strings.intern("tools");
	static final AString K_ROLE       = Strings.intern("role");
	static final AString K_CONTENT    = Strings.intern("content");
	static final AString K_STRUCTURED_CONTENT = Strings.intern("structuredContent");
	static final AString K_IS_ERROR   = Strings.intern("isError");
	static final AString K_TOOL_CALLS = Strings.intern("toolCalls");
	static final AString K_ID         = Strings.intern("id");
	static final AString K_NAME       = Strings.intern("name");
	static final AString K_ARGUMENTS  = Strings.intern("arguments");
	static final AString K_PARAMETERS = Strings.intern("parameters");
	static final AString K_RESPONSE_FORMAT = Strings.intern("responseFormat");
	static final AString K_SCHEMA      = Strings.intern("schema");
	static final AString K_TYPE        = Strings.intern("type");
	static final AString K_ONE_OF      = Strings.intern("oneOf");
	static final AString K_ANY_OF      = Strings.intern("anyOf");
	private static final AString K_CODE = Strings.intern("code");
	static final AString K_DESCRIPTION = Strings.intern("description");
	static final AString K_ENUM        = Strings.intern("enum");
	static final AString K_ITEMS       = Strings.intern("items");
	static final AString K_TOKENS         = Strings.intern("tokens");
	static final AString K_INPUT          = Strings.intern("input");
	static final AString K_OUTPUT         = Strings.intern("output");
	static final AString K_TOTAL          = Strings.intern("total");
	static final AString K_PROVIDER       = Strings.intern("provider");
	static final AString K_PROVIDERS      = Strings.intern("providers");
	static final AString K_MODELS         = Strings.intern("models");
	static final AString K_RESOURCE       = Strings.intern("resource");
	static final AString K_RECOMMENDED    = Strings.intern("recommended");
	static final AString K_TAGS           = Strings.intern("tags");

	// Role constants
	static final AString ROLE_SYSTEM    = Strings.intern("system");
	static final AString ROLE_USER      = Strings.intern("user");
	static final AString ROLE_ASSISTANT = Strings.intern("assistant");
	static final AString ROLE_TOOL      = Strings.intern("tool");

	// ========== Provider failures (ERRORS.md) ==========

	/** The {@code errorCode} of a call that made no connection, so the provider received nothing. */
	public static final String NOT_SENT = "model:not-sent";
	/** The {@code errorCode} of a call that connected and got no answer: the provider may have run it. */
	public static final String NO_RESPONSE = "model:no-response";
	/** The {@code errorCode} of a call the provider answered with an HTTP error, whose status is in {@code info}. */
	public static final String PROVIDER_ERROR = "model:provider-error";

	// Each names the provider and model and what failed. Where the provider
	// answered, the %s after the model takes providerNote: its status and its
	// error exactly as sent.

	/** The provider refused the venue's own API key: the operator's to fix. */
	public static final String OPERATOR_KEY_REFUSED =
		"Model provider %s refused the venue's API key for model %s%s; the venue operator must configure a valid key";
	/** The provider refused the API key the caller supplied, as input or from its own secrets. */
	public static final String CALLER_KEY_REFUSED =
		"Model provider %s refused the API key supplied for model %s%s; check the apiKey input or the secret it comes from";
	public static final String PROVIDER_RATE_LIMITED =
		"Model provider %s rate-limited the request for model %s%s; retry later";
	public static final String PROVIDER_TIMED_OUT =
		"Model provider %s did not answer in time for model %s%s; retry later";
	public static final String PROVIDER_FAILED =
		"Model provider %s failed to answer for model %s%s; retry later";
	/** No connection was made, so the provider received nothing. */
	public static final String PROVIDER_UNREACHABLE =
		"Could not reach model provider %s for model %s, so nothing was sent; check the url and retry";
	/** The connection failed once it was made: the provider may have run the request. */
	public static final String PROVIDER_CONNECTION_LOST =
		"Model provider %s lost the connection before answering for model %s; it may have run the request, so retrying may run it twice";
	/** The provider's stream ended with the reply unfinished. */
	public static final String REPLY_CUT_SHORT =
		"Model provider %s lost the connection before finishing its reply for model %s; retrying runs the request again";
	public static final String MODEL_NOT_FOUND =
		"Model provider %s has no model %s%s, or the url names no model API; check the model id and the url";
	public static final String FEATURE_NOT_SUPPORTED =
		"Model provider %s does not support a feature this request uses for model %s";
	public static final String REQUEST_REFUSED =
		"Model provider %s refused the request for model %s%s";
	public static final String MALFORMED_RESPONSE =
		"Model provider %s answered for model %s with a response the venue could not read";
	/** A context-size refusal, recognised by {@link AbstractLLMAdapter#CONTEXT_TOO_LARGE}. */
	public static final String PROVIDER_CONTEXT_TOO_LARGE = AbstractLLMAdapter.CONTEXT_TOO_LARGE
		+ ": model provider %s refused the request for model %s%s";
	/** Ollama refused the connection: almost always topology, Docker against the host (#224). */
	public static final String OLLAMA_UNREACHABLE = "Ollama not reachable at %s — if the venue runs in Docker,"
		+ " set adapters.langchain.ollamaUrl in venue config (or the OLLAMA_BASE_URL environment variable)"
		+ " to http://host.docker.internal:11434 and start Ollama with OLLAMA_HOST=0.0.0.0";

	/** Provider wording for a context-window refusal, read only to recognise one. */
	private static final List<String> CONTEXT_SIZE_MARKERS = List.of(
		"context_length_exceeded", "maximum context length", "prompt is too long",
		"input is too long", "too many input tokens", "request too large", "context window");

	@Override
	public String getName() {
		return "langchain";
	}

	@Override
	public String getDescription() {
		return "Connects to LangChain for advanced language model interactions. " +
			   "Provides seamless access to local and remote AI models with configurable parameters and system prompts. " +
			   "Ideal for natural language processing, AI-powered conversations, and intelligent content generation workflows.";
	}

	@Override
	public void installAssets() {
		// The adapter's own skill: v/skills/models lives and dies with this adapter.
		installSkill("ops-tools/models", "/skills/models.json");
		installModelCatalog();
		installAsset("langchain/models",    "/adapters/langchain/models.json");

		// Example configurations — stored in CAS, not in /v/ops/.
		installExampleAsset("/asset-examples/qwen.json");   // langchain:ollama:qwen3
	}

	/** Publishes provider operations and their model-operation presets from one data file. */
	private void installModelCatalog() {
		AMap<AString, ACell> manifest = readJsonMap("/adapters/langchain/model-catalog.json");
		AVector<ACell> providers = RT.ensureVector(manifest.get(K_PROVIDERS));
		if (providers == null) throw new IllegalStateException("model-catalog.json needs providers[]");
		for (long i = 0; i < providers.count(); i++) {
			AMap<AString, ACell> spec = RT.ensureMap(providers.get(i));
			AString provider = RT.ensureString(spec != null ? spec.get(K_NAME) : null);
			AString resource = RT.ensureString(spec != null ? spec.get(K_RESOURCE) : null);
			AString defaultModel = RT.ensureString(spec != null ? spec.get(Fields.DEFAULT) : null);
			AVector<ACell> models = RT.ensureVector(spec != null ? spec.get(K_MODELS) : null);
			if (provider == null || resource == null || defaultModel == null || models == null) {
				throw new IllegalStateException("Invalid model provider at index " + i);
			}

			AMap<AString, ACell> executable = withModelDefault(readJsonMap(resource.toString()), defaultModel);
			String providerOp = "v/ops/langchain/" + provider;
			AMap<AString, ACell> providerFacet = Models.modelFacet(executable)
				.assoc(Fields.DEFAULT, modelPath(provider, defaultModel))
				.assoc(K_RECOMMENDED, modelPaths(provider, RT.ensureMap(spec.get(K_RECOMMENDED))));
			// Provider+model calls and caller model overrides use the same defaults
			// as directly invoked presets; definitions remain the single source.
			AMap<AString, ACell> byModel = RT.ensureMap(providerFacet.get(Models.K_BY_MODEL));
			if (byModel == null) byModel = Maps.empty();
			for (long j = 0; j < models.count(); j++) {
				ACell modelSpec = models.get(j);
				AString id = RT.ensureString(RT.getIn(modelSpec, K_ID));
				AMap<AString, ACell> options = RT.ensureMap(RT.getIn(modelSpec, Models.K_OPTIONS));
				if (id != null && options != null) {
					AMap<AString, ACell> old = RT.ensureMap(byModel.get(id));
					byModel = byModel.assoc(id, layerModelProfile(old == null ? Maps.empty() : old,
						Maps.of(Models.K_OPTIONS, options)));
				}
			}
			providerFacet = providerFacet.assoc(Models.K_BY_MODEL, byModel);
			AMap<AString, ACell> providerMeta = executable.assoc(
				Models.K_MODEL_FACET, providerFacet);
			installAsset("langchain/" + provider, providerMeta);

			for (long j = 0; j < models.count(); j++) {
				AMap<AString, ACell> modelSpec = RT.ensureMap(models.get(j));
				AString id = RT.ensureString(modelSpec != null ? modelSpec.get(K_ID) : null);
				if (id == null) throw new IllegalStateException(
					"Invalid model at providers[" + i + "].models[" + j + "]");
				AMap<AString, ACell> facet = modelSpecificProfile(executable, id);
				AMap<AString, ACell> declaredFacet = Maps.empty();
				ACell options = modelSpec.get(Models.K_OPTIONS);
				ACell budget = modelSpec.get(AbstractLLMAdapter.K_BUDGET);
				if (options != null) declaredFacet = declaredFacet.assoc(Models.K_OPTIONS, options);
				if (budget != null) declaredFacet = declaredFacet.assoc(AbstractLLMAdapter.K_BUDGET, budget);
				facet = layerModelProfile(facet, declaredFacet)
					.assoc(K_ID, id)
					.assoc(K_PROVIDER, Strings.create(providerOp));
				ACell tags = modelSpec.get(K_TAGS);
				if (tags != null) facet = facet.assoc(K_TAGS, tags);

				AMap<AString, ACell> modelMeta = withModelDefaults(executable, id,
					RT.ensureMap(modelSpec.get(Fields.DEFAULT)))
					.assoc(Fields.NAME, valueOr(modelSpec.get(Fields.NAME),
						Strings.create(provider + " / " + id)))
					.assoc(Fields.DESCRIPTION, valueOr(modelSpec.get(Fields.DESCRIPTION), Strings.create(
						"Model preset for " + id + " through the " + provider + " provider operation.")))
					.assoc(Models.K_MODEL_FACET, facet);
				installModel(provider + "/" + id, modelMeta);
			}
		}
	}

	private AMap<AString, ACell> readJsonMap(String resourcePath) {
		try {
			AMap<AString, ACell> map = RT.ensureMap(JSON.parse(readResource(resourcePath)));
			if (map == null) throw new IllegalStateException("Resource is not a JSON object: " + resourcePath);
			return map;
		} catch (java.io.IOException e) {
			throw new IllegalStateException("Cannot read adapter resource " + resourcePath, e);
		}
	}

	private static AMap<AString, ACell> withModelDefault(AMap<AString, ACell> meta, AString model) {
		return withModelDefaults(meta, model, null);
	}

	private static AMap<AString, ACell> withModelDefaults(AMap<AString, ACell> meta, AString model,
			AMap<AString, ACell> modelDefaults) {
		AMap<AString, ACell> operation = RT.ensureMap(meta.get(Fields.OPERATION));
		if (operation == null) throw new IllegalStateException("Model provider asset needs operation metadata");
		AMap<AString, ACell> defaults = RT.ensureMap(operation.get(Fields.DEFAULT));
		if (defaults == null) defaults = Maps.empty();
		if (modelDefaults != null) {
			for (var entry : modelDefaults.entrySet()) defaults = defaults.assoc(entry.getKey(), entry.getValue());
		}
		operation = operation.assoc(Fields.DEFAULT, defaults.assoc(AbstractLLMAdapter.K_MODEL, model));
		return meta.assoc(Fields.OPERATION, operation);
	}

	private static ACell valueOr(ACell value, ACell fallback) {
		return (value != null) ? value : fallback;
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> modelSpecificProfile(AMap<AString, ACell> providerMeta,
			AString modelId) {
		AMap<AString, ACell> byModel = RT.ensureMap(
			Models.modelFacet(providerMeta).get(Models.K_BY_MODEL));
		AMap<AString, ACell> profile = (byModel != null) ? RT.ensureMap(byModel.get(modelId)) : null;
		return (profile != null) ? profile : Maps.empty();
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> layerModelProfile(AMap<AString, ACell> base,
			AMap<AString, ACell> override) {
		AMap<AString, ACell> result = base;
		for (var entry : override.entrySet()) {
			ACell under = result.get(entry.getKey());
			ACell value = entry.getValue();
			if (under instanceof AMap && value instanceof AMap) {
				AMap<AString, ACell> merged = (AMap<AString, ACell>) under;
				for (var inner : ((AMap<AString, ACell>) value).entrySet()) {
					merged = merged.assoc(inner.getKey(), inner.getValue());
				}
				value = merged;
			}
			result = result.assoc(entry.getKey(), value);
		}
		return result;
	}

	private static AString modelPath(AString provider, AString id) {
		return Strings.create("v/models/" + provider + "/" + id);
	}

	private static AMap<AString, ACell> modelPaths(AString provider, AMap<AString, ACell> ids) {
		AMap<AString, ACell> paths = Maps.empty();
		if (ids == null) return paths;
		for (var entry : ids.entrySet()) {
			AString id = RT.ensureString(entry.getValue());
			if (id != null) paths = paths.assoc(entry.getKey(), modelPath(provider, id));
		}
		return paths;
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String subOp = getSubOperation(meta);
		if (subOp == null) {
			return CompletableFuture.failedFuture(
				new InvalidInputException("Method not specified. Use 'langchain:ollama:modelName' or 'langchain:openai'")
			);
		}

		// Discovery: providers + models with CALLER-RELATIVE readiness (see
		// the models skill). IO-bound (ollama probe) → virtual executor.
		if ("models".equals(subOp)) {
			final ACell modelsInput = input;
			return CompletableFuture.supplyAsync(() -> handleModels(ctx, modelsInput), VIRTUAL_EXECUTOR);
		}

		// subOp may be "ollama:modelName" or "openai" etc.
		String[] subParts = subOp.split(":", 2);
		String provider = subParts[0];

		// Get URL parameter
		AString urlParam = RT.ensureString(RT.getIn(input, "url"));
		if (urlParam != null) {
			try {
				urlParam = Strings.create(covia.utils.HTTPURLs.normalize(urlParam.toString()).toString());
			} catch (InvalidInputException e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		// Get model parameter from subParts[1] if provided, otherwise from input
		String modelName = (subParts.length > 1) ? subParts[1] : null;
		if (modelName == null) {
			AString modelParam = RT.ensureString(RT.getIn(input, "model"));
			modelName = (modelParam != null) ? modelParam.toString() : null;
		}
		final Models.Resolved resolvedModel;
		try {
			resolvedModel = AbstractLLMAdapter.resolveModel(engine, Asset.fromMeta(meta),
				(modelName != null) ? Strings.create(modelName) : null, null, ctx);
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(
				new CannotContinueException("Cannot resolve model: " + describeFailure(e), e));
		}
		final String finalModelName = (resolvedModel.modelId() != null)
			? resolvedModel.modelId().toString() : null;

		// Resolve the API key for the endpoint it is going to: the url the caller
		// named, else the provider's own. A granted key's url caveat is checked
		// against that destination.
		final String destination = (urlParam != null) ? urlParam.toString() : defaultBaseUrl(provider);
		final ApiKey key;
		try {
			key = resolveApiKey(meta, input, ctx, destination);
		} catch (AuthException e) {
			return CompletableFuture.failedFuture(e);
		}
		final String apiKey = key.value();

		// Providers that need a key must fail fast with a clear message —
		// without this, langchain4j's Anthropic builder throws synchronously
		// (breaking the CompletableFuture contract) and OpenAI silently sends
		// a request with junk auth, producing the misleading "you didn't provide
		// an API key" error from OpenAI's server. See #91, #780.
		if (providerNeedsApiKey(provider) && (apiKey == null || apiKey.isBlank())) {
			AString apiKeyParam = RT.ensureString(RT.getIn(input, "apiKey"));
			String keyRef = keyReference(meta);
			String hint = apiKeyParam != null ? apiKeyParam.toString()
					: keyRef != null ? keyRef
					: "<no apiKey or operation.secretKey configured>";
			return CompletableFuture.failedFuture(
				new CannotContinueException("API key not found for provider '" + provider + "' at " + hint, null)
			);
		}
		if (finalModelName == null || finalModelName.isBlank()) {
			return CompletableFuture.failedFuture(
				new InvalidInputException("Model not specified for provider '" + provider + "'"));
		}

		// A url is an outbound target like any other: it passes the venue's SSRF guard.
		String urlRefused = checkUrl(ctx, urlParam);
		if (urlRefused != null) return CompletableFuture.failedFuture(new CannotContinueException(urlRefused, null));

		// Optional sampling/bounds parameters (#218): temperature and topP pass
		// through to every provider; maxTokens (covia#198) is honoured by the
		// anthropic provider (its API requires max_tokens; the client default
		// stands otherwise) and currently ignored by the others.
		final ModelTuning tuning = extractTuning(input, resolvedModel.executionProfile());

		// Ollama base URL resolution (#224): explicit url > venue config >
		// OLLAMA_BASE_URL env > localhost default — agents stay
		// topology-agnostic; only the venue deployment knows where Ollama lives.
		final String ollamaUrl = "ollama".equals(provider) ? resolveOllamaUrl(urlParam) : null;
		final AString effectiveUrl = (ollamaUrl != null) ? Strings.create(ollamaUrl) : urlParam;
		// The venue's Ollama URL is the operator's choice; one a caller named is not.
		final String operatorUrl = (ollamaUrl != null && urlParam == null) ? ollamaUrl : null;

		// Response format: "json", "text", or {name, schema} map
		ACell responseFormatCell = RT.getIn(input, K_RESPONSE_FORMAT);

		// Build the ChatModel. The selected operation's data has already supplied
		// any default, with caller input winning.
		final String resolvedModelName = finalModelName;
		final ModelHttpClientBuilder http = new ModelHttpClientBuilder(engine, ctx, operatorUrl);
		final StreamedChatModel chatModel = buildProviderModel(provider, finalModelName, apiKey, effectiveUrl, tuning,
			toResponseFormat(responseFormatCell), http);
		if (chatModel == null) {
			return CompletableFuture.failedFuture(
				new InvalidInputException("Unknown provider: '" + provider + "'. Supported: ollama, openai, anthropic, gemini, xai, deepseek, mistral, openrouter")
			);
		}

		if (CVMBool.TRUE.equals(RT.getIn(input, Fields.STREAM)) && ctx.getJob() != null) {
			chatModel.watchedBy(progressOf(ctx.getJob()));
		}

		// Build messages: either from explicit messages array or from prompt string
		final AVector<ACell> messages;
		ACell messagesCell = RT.getIn(input, K_MESSAGES);
		if (messagesCell instanceof AVector) {
			@SuppressWarnings("unchecked")
			AVector<ACell> m = (AVector<ACell>) messagesCell;
			messages = m;
		} else {
			// Convert prompt/systemPrompt to messages
			AString prompt = RT.ensureString(RT.getIn(input, "prompt"));
			if (prompt == null) prompt = DEFAULT_PROMPT;
			AString systemPromptParam = RT.ensureString(RT.getIn(input, "systemPrompt"));
			AString sysContent = (systemPromptParam != null) ? systemPromptParam : DEFAULT_SYSTEM_PROMPT;
			messages = Vectors.of(
				(ACell) Maps.of(K_ROLE, ROLE_SYSTEM, K_CONTENT, sysContent),
				(ACell) Maps.of(K_ROLE, ROLE_USER, K_CONTENT, prompt)
			);
		}

		@SuppressWarnings("unchecked")
		AVector<ACell> tools = (AVector<ACell>) ((RT.getIn(input, K_TOOLS) instanceof AVector) ? RT.getIn(input, K_TOOLS) : null);

		// LangChain4j's provider messages require tool results as text. Build a
		// provider-only copy here, before handing work to the provider worker.
		// The canonical agent messages retain their exact structuredContent for
		// session persistence; this narrow conversion also avoids #334's hang
		// when nested Convex collections reached the Anthropic worker unchanged.
		// The same copy leaves out turns that say nothing, then applies the role
		// rule for the declared provider (AGENT_CONTEXT.md §3.5): a system message
		// after the conversation has begun must not be hoisted into the cached
		// head, and is placed against the turns the provider is actually sent.
		final NormalisedMessages sent = withoutSilentTurns(
			serialiseToolResultsForProvider(messages), cacheMarksOf(input, tuning), provider, finalModelName);
		final NormalisedMessages normalised = "anthropic".equals(provider) && tuning.options().nativeSystemMessages()
			? normaliseNativeSystemMessages(sent.messages(), sent.cacheMarks(),
				AbstractLLMAdapter.labelDialect(resolvedModel.executionProfile()))
			: normaliseSystemMessages(sent.messages(), sent.cacheMarks(),
			AbstractLLMAdapter.modelOptionText(resolvedModel.executionProfile(), OPT_SYSTEM_MESSAGES),
			AbstractLLMAdapter.labelDialect(resolvedModel.executionProfile()));
		final AVector<ACell> providerMessages = normalised.messages();
		final Set<Long> cacheMarks = normalised.cacheMarks();

		// Prompt-based callers expect {response: "..."} output
		final boolean legacyOutput = !(messagesCell instanceof AVector);

		final RequestContext rctx = ctx;
		// Interruptible execution: submit() (not supplyAsync) so that cancelling
		// the returned future interrupts the worker thread, closing the in-flight
		// HTTP call to the provider. CompletableFuture.cancel(true) alone never
		// interrupts supplyAsync work — the whenComplete bridge below forwards
		// cancellation to the submitted task. This covers both paths: the default
		// job-aware invoke wires Job.cancel() to future.cancel(true), and the
		// agent loop's L3 timeout (AbstractLLMAdapter.invokeLevel3) cancels the
		// future directly.
		final CompletableFuture<ACell> pending = new CompletableFuture<>();
		Future<?> worker = VIRTUAL_EXECUTOR.submit(() -> {
			try {
				// Resolve asset-referenced image blocks to inline data (covia#198):
				// the job record keeps the ~tiny reference, not the image bytes.
				AVector<ACell> resolvedMessages = resolveImageRefs(providerMessages, rctx);
				ACell result;
				try {
					result = callModel(provider, resolvedModelName, chatModel, resolvedMessages, tools,
						responseFormatCell, cacheMarks, tuning.options().emptyResponse());
				} catch (RuntimeException e) {
					throw providerFailure(provider, resolvedModelName, key.operators(), ollamaUrl, http.retryAfter(), e);
				}
				if (legacyOutput) {
					// Wrap assistant message as {response: content}
					AString content = RT.ensureString(RT.getIn(result, K_CONTENT));
					result = Maps.of(Strings.intern("response"), (content != null) ? content : Strings.create(""));
				}
				pending.complete(result);
			} catch (Throwable t) {
				pending.completeExceptionally(t);
			}
		});
		pending.whenComplete((r, e) -> {
			if (pending.isCancelled()) worker.cancel(true);
		});
		return pending;
	}

	/** In a model call's progress: bytes of response received, which grows for as long as the provider is there. */
	public static final AString K_RECEIVED = Strings.intern("received");

	/**
	 * Publishes a reply as {@code job}'s progress while it is written:
	 * {@code data} holds {@code received}, and {@code content}, the text so far
	 * once there is some. Text a model writes as its reasoning is left out.
	 */
	private static StreamedChatModel.Watcher progressOf(Job job) {
		return (text, received) -> {
			AMap<AString, ACell> data = Maps.of(K_RECEIVED, CVMLong.create(received));
			String visible = visibleSoFar(text);
			if (!visible.isEmpty()) data = data.assoc(K_CONTENT, Strings.create(visible));
			job.progress(MODEL_WORKING, data);
		};
	}

	private static final String THINK_START = "<think>";

	/** The part of an unfinished reply that is not reasoning in {@code <think>} tags, as {@link #stripThinkTags} leaves it. */
	static String visibleSoFar(String text) {
		if (text.contains("</think>")) return stripThinkTags(text);
		String start = text.stripLeading();
		boolean reasoning = start.startsWith(THINK_START) || THINK_START.startsWith(start);
		return reasoning ? "" : text;
	}

	// ========== Model construction ==========

	/** Optional shared tuning and provider-native request fields passed through
	 *  to the provider builders. Anthropic requires an effective
	 *  {@code maxTokens}; its operation metadata supplies the built-in default
	 *  before this edge. */
	record ModelTuning(Integer maxTokens, Double temperature, Double topP, Boolean cache,
			AMap<?, ?> providerOptions, ModelCallOptions options) {
		ModelTuning(Integer maxTokens, Double temperature, Double topP, Boolean cache, AMap<?, ?> providerOptions) {
			this(maxTokens, temperature, topP, cache, providerOptions, ModelCallOptions.DEFAULT);
		}
		static final ModelTuning NONE = new ModelTuning(null, null, null, null, null);

		/** Prompt caching is on unless the call says {@code cache: false}. */
		boolean caching() {
			return cache == null || cache;
		}

		/** Provider-native request fields, converted only at the provider edge.
		 *  A null/empty map means "let the provider choose". */
		Map<String, Object> nativeOptions() {
			return providerOptions == null || providerOptions.isEmpty()
				? null : JSON.jsonMap(providerOptions);
		}
	}

	/** Reads maxTokens/temperature/topP from the op input. Numeric fields
	 *  accept integers and doubles alike — {@code temperature: 0} arrives as
	 *  a long from JSON and must not be dropped (it's the deterministic-
	 *  extraction case that motivated #218). A bad setting is the setup the
	 *  call runs under, so it is a {@code ConfigurationException}. */
	static ModelTuning extractTuning(ACell input) {
		return extractTuning(input, Maps.empty());
	}

	static ModelTuning extractTuning(ACell input, AMap<AString, ACell> profile) {
		Integer maxTokens = asPositiveInt(RT.getIn(input, "maxTokens"), "maxTokens");
		ACell cacheCell = RT.getIn(input, K_CACHE);
		Boolean cache = (cacheCell instanceof CVMBool b) ? b.booleanValue() : null;
		ACell optionsCell = RT.getIn(input, AbstractLLMAdapter.K_PROVIDER_OPTIONS);
		if (optionsCell != null && !(optionsCell instanceof AMap<?, ?>)) {
			throw new ConfigurationException("providerOptions must be a map");
		}
		return new ModelTuning(maxTokens,
			asDouble(RT.getIn(input, "temperature"), "temperature"),
			asDouble(RT.getIn(input, "topP"), "topP"),
			cache, (AMap<?, ?>) optionsCell, ModelCallOptions.resolve(profile, input));
	}

	private static Integer asPositiveInt(ACell value, String field) {
		if (value == null) return null;
		if (!(value instanceof CVMLong number)) {
			throw new ConfigurationException(field + " must be a positive integer, got: " + value);
		}
		long n = number.longValue();
		if (n <= 0 || n > Integer.MAX_VALUE) {
			throw new ConfigurationException(field + " must be between 1 and "
				+ Integer.MAX_VALUE + ", got: " + n);
		}
		return (int) n;
	}

	/** The {@code cache} input: prompt caching on or off for this call. */
	static final AString K_CACHE = Strings.intern("cache");

	/**
	 * The message indices this call marks as prompt-cache breakpoints — the
	 * caller's {@code cacheMarks}, honoured only while caching is on. The agent
	 * runtime sends the band boundaries of AGENT_CONTEXT.md §3.1.
	 */
	static Set<Long> cacheMarksOf(ACell input, ModelTuning tuning) {
		// Automatic caching owns the moving conversation mark; retaining both
		// automatic and explicit conversation marks can exceed the four slots.
		if (tuning.options().automaticCaching()) return Set.of();
		if (!tuning.caching()) return Set.of();
		AVector<ACell> marks = RT.ensureVector(RT.getIn(input, AbstractLLMAdapter.K_CACHE_MARKS));
		if (marks == null || marks.isEmpty()) return Set.of();
		Set<Long> out = new java.util.HashSet<>();
		for (long i = 0; i < marks.count(); i++) {
			CVMLong idx = RT.ensureLong(marks.get(i));
			if (idx != null && idx.longValue() >= 0) out.add(idx.longValue());
		}
		return out;
	}

	private static Double asDouble(ACell v, String field) {
		if (v == null) return null;
		convex.core.data.prim.CVMDouble d = RT.castDouble(v);
		if (d == null) throw new ConfigurationException(field + " must be a number, got: " + v);
		return d.doubleValue();
	}

	/** Ollama base URL (#224): explicit input {@code url} wins, then venue
	 *  config {@code adapters.langchain.ollamaUrl}, then the
	 *  {@code OLLAMA_BASE_URL} environment variable, then localhost. */
	String resolveOllamaUrl(AString urlParam) {
		AMap<AString, ACell> cfg = (engine != null) ? engine.adapterConfig("langchain") : null;
		return resolveOllamaUrl(urlParam, cfg, System.getenv("OLLAMA_BASE_URL"));
	}

	static String resolveOllamaUrl(AString urlParam, AMap<AString, ACell> adapterConfig, String env) {
		if (urlParam != null) return urlParam.toString();
		AString configured = RT.ensureString(RT.getIn(adapterConfig, "ollamaUrl"));
		if (configured != null) return configured.toString();
		if (env != null && !env.isBlank()) return env;
		return "http://localhost:11434";
	}

	/**
	 * The failure a provider call reports, typed for what went wrong
	 * (ERRORS.md): a langchain4j or connection failure becomes the Covia type,
	 * named by provider and model, with what the provider said where it
	 * answered ({@link #providerNote}). The venue's own refusal of the
	 * request ({@link ModelHttpClientBuilder}) is reported as it is. Anything
	 * else, a cancellation included, passes on unchanged.
	 *
	 * <p>The type says what failed. A refused key or a missing model is the
	 * setup the call runs under, so {@code ConfigurationException}; a provider
	 * that cannot be reached or did not answer this call, which is sent once,
	 * is {@code UnavailableException}; anything about this request's content,
	 * or a response that holds no answer, is {@code InvalidInputException},
	 * {@code ResponseException} or {@code UnsupportedException}. The agent
	 * harness relies on this split (AGENT_LOOP.md §3.4). Its code says whether
	 * the provider got the request: {@link #NOT_SENT}, {@link #NO_RESPONSE} or
	 * {@link #PROVIDER_ERROR}.</p>
	 *
	 * @param operatorKey whether the API key sent is the venue's own, which
	 *        says who can fix a refused key
	 * @param ollamaUrl the Ollama base URL called, or null for a hosted provider
	 */
	static RuntimeException providerFailure(String provider, String model, boolean operatorKey,
			String ollamaUrl, RuntimeException e) {
		return providerFailure(provider, model, operatorKey, ollamaUrl, null, e);
	}

	/** @param retryAfter the seconds the provider's answer asked its caller to wait, or null when it didn't */
	static RuntimeException providerFailure(String provider, String model, boolean operatorKey,
			String ollamaUrl, Long retryAfter, RuntimeException e) {
		if (e instanceof CoviaException || causedBy(e, InterruptedException.class)) return e;
		if (e instanceof dev.langchain4j.exception.NonRetriableException
				&& e.getCause() instanceof CoviaException refused) return refused;
		Integer status = httpStatus(e);
		String note = providerNote(status, e);
		CoviaException failure;
		String code = (status != null) ? PROVIDER_ERROR : null;
		if (isConnectFailure(e)) {
			code = NOT_SENT;
			if (ollamaUrl != null) {
				// Almost always topology: a Dockerised venue reaching for its own localhost (#224).
				String at = origin(ollamaUrl);
				failure = new UnavailableException(OLLAMA_UNREACHABLE.formatted(at != null ? at : "its configured url"));
			} else {
				failure = new UnavailableException(PROVIDER_UNREACHABLE.formatted(provider, model));
			}
		} else if (e instanceof StreamedChatModel.CutShort) {
			code = NO_RESPONSE;
			failure = new UnavailableException(REPLY_CUT_SHORT.formatted(provider, model));
		} else if (e instanceof StreamedChatModel.StreamError error) {
			code = PROVIDER_ERROR;
			failure = streamFailure(provider, model, error.body());
		} else if (e instanceof dev.langchain4j.model.ollama.OllamaStreamingException) {
			code = PROVIDER_ERROR;
			failure = new UnavailableException(PROVIDER_FAILED.formatted(provider, model, " (" + e.getMessage() + ")"));
		} else if (e instanceof dev.langchain4j.exception.AuthenticationException) {
			// langchain4j maps 401 and 403 alike; only a 401 says the key was not accepted.
			String refused = Integer.valueOf(403).equals(status) ? REQUEST_REFUSED
				: operatorKey ? OPERATOR_KEY_REFUSED : CALLER_KEY_REFUSED;
			failure = new ConfigurationException(refused.formatted(provider, model, note));
		} else if (e instanceof dev.langchain4j.exception.RateLimitException) {
			failure = new UnavailableException(PROVIDER_RATE_LIMITED.formatted(provider, model, note));
		} else if (e instanceof dev.langchain4j.exception.TimeoutException) {
			if (status == null) code = NO_RESPONSE;
			failure = new UnavailableException(PROVIDER_TIMED_OUT.formatted(provider, model, note));
		} else if (e instanceof dev.langchain4j.exception.InternalServerException && status == null) {
			// With no HTTP answer behind it, this is a response the provider
			// sent successfully that holds no answer: langchain4j raises an
			// OpenAI-format response with no choices, or only an error, as a
			// server error, once and without retrying it (MODELS.md §5.3).
			// An error the response holds is only in the exception's text,
			// which is never passed on. Once langchain4j reports this case
			// distinctly, match on that and pass the provider's message on as
			// providerNote does (#718).
			failure = new ResponseException(ProviderStop.NO_ANSWER.formatted(provider, model, ""));
		} else if (e instanceof dev.langchain4j.exception.InternalServerException) {
			failure = new UnavailableException(PROVIDER_FAILED.formatted(provider, model, note));
		} else if (e instanceof dev.langchain4j.exception.ModelNotFoundException) {
			failure = new ConfigurationException(MODEL_NOT_FOUND.formatted(provider, model, note));
		} else if (e instanceof dev.langchain4j.exception.UnsupportedFeatureException) {
			failure = new UnsupportedException(FEATURE_NOT_SUPPORTED.formatted(provider, model));
		} else if (e instanceof dev.langchain4j.exception.ContentFilteredException) {
			code = null; // a decline has a code and info of its own
			failure = new ModelDeclinedException(ProviderStop.DECLINED.formatted(provider, model, ""), provider, model, null);
		} else if (e instanceof dev.langchain4j.exception.InvalidRequestException) {
			failure = mentionsContextSize(e)
				? new InvalidInputException(PROVIDER_CONTEXT_TOO_LARGE.formatted(provider, model, note))
				: new ResponseException(REQUEST_REFUSED.formatted(provider, model, note));
		} else if (e instanceof dev.langchain4j.exception.JsonReadException
				|| (status == null && causedBy(e, com.fasterxml.jackson.core.JacksonException.class))) {
			// The whole answer arrived. Jackson's exceptions are IOExceptions, so this comes before those.
			failure = new ResponseException(MALFORMED_RESPONSE.formatted(provider, model));
		} else if (status != null) {
			failure = new ResponseException(REQUEST_REFUSED.formatted(provider, model, note));
		} else if (causedBy(e, java.io.IOException.class)) {
			// The HTTP client wraps every IOException in a bare RuntimeException.
			code = NO_RESPONSE;
			failure = new UnavailableException(PROVIDER_CONNECTION_LOST.formatted(provider, model));
		} else {
			return e;
		}
		failure.initCause(e);
		return (code == null) ? failure : failure.recording(code, failureInfo(provider, model, status, retryAfter, e));
	}

	private static final AString K_PARAM = Strings.intern("param");

	/**
	 * Whether a provider refused a request only because it was to be streamed,
	 * as OpenAI does some models for an organisation it has not verified: a 400
	 * that names {@code stream} as the parameter at fault.
	 */
	static boolean refusesStreaming(Throwable e) {
		if (!Integer.valueOf(400).equals(httpStatus(e))) return false;
		return Fields.STREAM.equals(RT.getIn(errorDetail(jsonObject(httpFailure(e).getMessage())), K_PARAM));
	}

	/** What a failed call records beside its code: who was asked, and what a provider that answered said. */
	private static AMap<AString, ACell> failureInfo(String provider, String model, Integer status, Long retryAfter, Throwable e) {
		AMap<AString, ACell> info = Maps.of(Fields.PROVIDER, Strings.create(provider), Fields.MODEL, Strings.create(model));
		String answer = (e instanceof StreamedChatModel.StreamError error) ? error.body()
			: (status != null) ? httpFailure(e).getMessage() : null;
		if (answer == null) return info;
		if (status != null) info = info.assoc(Fields.HTTP_STATUS, CVMLong.create(status));
		AMap<AString, ACell> detail = errorDetail(jsonObject(answer));
		ACell said = errorCode(detail);
		if (said != null) info = info.assoc(Fields.PROVIDER_CODE, said);
		AMap<AString, ACell> metadata = RT.ensureMap(RT.getIn(detail, Fields.METADATA));
		if (metadata != null) info = info.assoc(Fields.PROVIDER_METADATA, metadata);
		return (retryAfter == null) ? info : info.assoc(Fields.RETRY_AFTER, CVMLong.create(retryAfter));
	}

	/** Where a provider's JSON answer describes its error: the {@code error} object, else the answer itself. */
	private static AMap<AString, ACell> errorDetail(AMap<AString, ACell> answer) {
		return (RT.getIn(answer, Fields.ERROR) instanceof AMap<?, ?> object) ? RT.ensureMap(object) : answer;
	}

	/** The provider's own code for an error, a string or a number, else its {@code type}, else null. */
	private static ACell errorCode(AMap<AString, ACell> detail) {
		ACell code = RT.getIn(detail, K_CODE);
		return (code instanceof AString || code instanceof CVMLong) ? code : RT.ensureString(RT.getIn(detail, K_TYPE));
	}

	/** A status for a message, from httpStatus: " (HTTP 400)", or nothing when unknown. */
	static String httpNote(Integer status) {
		return (status != null) ? " (HTTP " + status + ")" : "";
	}

	/**
	 * The status and the provider's error exactly as it sent it, for a message:
	 * " (HTTP 403, permission_error: This key may not use that model)". From
	 * a JSON answer that is {@code message}, after {@code code} or {@code type}
	 * beside it, from the {@code error} object or the answer itself, or an
	 * {@code error} that is a string. Any other answer is passed on whole.
	 * Nothing is edited or shortened (ERRORS.md).
	 */
	static String providerNote(Integer status, Throwable e) {
		var http = httpFailure(e);
		if (http == null) return httpNote(status);
		String body = http.getMessage();
		if (body == null || body.isBlank()) return httpNote(status);
		return errorNote("HTTP " + status, body);
	}

	/**
	 * The failure for an error the provider reported inside its stream, once it
	 * had begun to answer: the request was accepted, so a refusal of its content
	 * is the only one that is the request's fault.
	 */
	private static CoviaException streamFailure(String provider, String model, String body) {
		String note = errorNote(null, body);
		AMap<AString, ACell> answer = jsonObject(body);
		AString type = RT.ensureString(RT.getIn(answer, Fields.ERROR, K_TYPE));
		return switch ((type != null) ? type.toString() : "") {
			case "rate_limit_error" -> new UnavailableException(PROVIDER_RATE_LIMITED.formatted(provider, model, note));
			case "invalid_request_error" -> new ResponseException(REQUEST_REFUSED.formatted(provider, model, note));
			default -> new UnavailableException(PROVIDER_FAILED.formatted(provider, model, note));
		};
	}

	/** " (status, code: message)" from a provider's error body, without the status when there is none. */
	private static String errorNote(String status, String body) {
		AString code = null;
		AString said = null;
		AMap<AString, ACell> answer = jsonObject(body);
		if (answer != null) {
			if (answer.get(Fields.ERROR) instanceof AString error) {
				said = error;
			} else {
				AMap<AString, ACell> detail = errorDetail(answer);
				said = RT.ensureString(detail.get(Fields.MESSAGE));
				code = RT.ensureString(detail.get(K_CODE));
				if (code == null) code = RT.ensureString(detail.get(K_TYPE));
			}
		}
		String at = (status != null) ? status : "";
		if (said != null && code != null) at += (at.isEmpty() ? "" : ", ") + code;
		return " (" + at + (at.isEmpty() ? "" : ": ") + ((said != null) ? said : body) + ")";
	}

	private static AMap<AString, ACell> jsonObject(String text) {
		try {
			return (JSON.parse(text) instanceof AMap<?, ?> object) ? RT.ensureMap(object) : null;
		} catch (RuntimeException notJson) {
			return null;
		}
	}

	/** The status of the HTTP answer behind a langchain4j failure, or null when there was none. */
	private static Integer httpStatus(Throwable e) {
		var http = httpFailure(e);
		return (http != null) ? http.statusCode() : null;
	}

	private static dev.langchain4j.exception.HttpException httpFailure(Throwable e) {
		for (Throwable t = e; t != null; t = (t.getCause() != t) ? t.getCause() : null) {
			if (t instanceof dev.langchain4j.exception.HttpException http) return http;
		}
		return null;
	}

	private static boolean causedBy(Throwable e, Class<? extends Throwable> type) {
		for (Throwable t = e; t != null; t = (t.getCause() != t) ? t.getCause() : null) {
			if (type.isInstance(t)) return true;
		}
		return false;
	}

	/** Whether no connection was made, so nothing was sent: refused, no route, no such host, no TLS
	 *  handshake, or no connect in time. */
	private static boolean isConnectFailure(Throwable e) {
		return e instanceof dev.langchain4j.exception.UnresolvedModelServerException
			|| causedBy(e, java.net.ConnectException.class)
			|| causedBy(e, javax.net.ssl.SSLHandshakeException.class) || answeredInPlainText(e)
			|| causedBy(e, java.net.UnknownHostException.class)
			|| causedBy(e, java.net.NoRouteToHostException.class)
			|| causedBy(e, java.net.http.HttpConnectTimeoutException.class)
			|| causedBy(e, java.nio.channels.UnresolvedAddressException.class);
	}

	/**
	 * Whether a TLS handshake was answered in plain text. The JDK gives that no
	 * type of its own, only {@code SSLException}, which a connection that breaks
	 * later also raises, so its wording decides. In other words it would count
	 * as a request that may have been sent, the safe way to be wrong.
	 */
	private static boolean answeredInPlainText(Throwable e) {
		for (Throwable t = e; t != null; t = (t.getCause() != t) ? t.getCause() : null) {
			if (t instanceof javax.net.ssl.SSLException && t.getMessage() != null
				&& t.getMessage().contains("recognized SSL message")) return true;
		}
		return false;
	}

	/** Whether the provider's own text says the context exceeded the model's window. */
	private static boolean mentionsContextSize(Throwable e) {
		for (Throwable t = e; t != null; t = (t.getCause() != t) ? t.getCause() : null) {
			String message = t.getMessage();
			if (message == null) continue;
			String m = message.toLowerCase(java.util.Locale.ROOT);
			for (String marker : CONTEXT_SIZE_MARKERS) {
				if (m.contains(marker)) return true;
			}
		}
		return false;
	}

	static boolean providerNeedsApiKey(String provider) {
		return "openai".equals(provider) || "anthropic".equals(provider) || "gemini".equals(provider)
			|| "xai".equals(provider) || "deepseek".equals(provider)
			|| "mistral".equals(provider) || "openrouter".equals(provider);
	}

	/**
	 * Probes an Ollama server for a model's advertised capabilities — the
	 * {@code capabilities} list from {@code /api/show}, e.g.
	 * {@code ["completion", "tools", "vision"]}. This is the only provider whose
	 * tool-calling support is discoverable in advance: langchain4j's own
	 * {@code Capability} enum has no tool capability, and the hosted providers'
	 * {@code /models} endpoints don't report one (#205).
	 *
	 * <p>Best-effort and side-effect-free. Returns {@code null} when capabilities
	 * cannot be determined — the server is unreachable, the model is not
	 * installed, or the Ollama version predates capability reporting. Callers
	 * treat {@code null} as "unknown", never as a negative. A short timeout and
	 * zero retries keep this from stalling its caller when Ollama is absent
	 * (a refused connection returns immediately).</p>
	 *
	 * @param baseUrl Ollama base URL (e.g. {@code http://localhost:11434})
	 * @param operatorUrl whether the venue chose {@code baseUrl} rather than a
	 *        caller, so its requests pass the address policy
	 * @param model   model name (e.g. {@code qwen2.5})
	 * @return the advertised capabilities, or {@code null} if undeterminable
	 */
	public static java.util.List<String> ollamaModelCapabilities(Engine engine, RequestContext ctx, String baseUrl,
			boolean operatorUrl, String model) {
		try {
			OllamaModelCard card = OllamaModels.builder()
				.httpClientBuilder(new ModelHttpClientBuilder(engine, ctx, operatorUrl ? baseUrl : null).withReadTimeout())
				.baseUrl(baseUrl)
				.timeout(Duration.ofSeconds(2))
				.maxRetries(0)
				.build()
				.modelCard(model)
				.content();
			java.util.List<String> caps = (card != null) ? card.getCapabilities() : null;
			return (caps != null && !caps.isEmpty()) ? caps : null;
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static StreamedChatModel buildProviderModel(String provider, String modelName, String apiKey, AString urlParam,
			ModelTuning tuning, ResponseFormat responseFormat, ModelHttpClientBuilder http) {
		String baseUrl = (urlParam != null) ? urlParam.toString() : defaultBaseUrl(provider);
		if (baseUrl == null) return null;
		return switch (provider) {
			case "ollama" -> buildOllamaModel(baseUrl, modelName, CONNECT_TIMEOUT, tuning, http);
			case "anthropic" -> buildAnthropicModel(apiKey, baseUrl, modelName, CONNECT_TIMEOUT, tuning, responseFormat, http);
			// OpenRouter fronts many vendors; model ids are vendor-prefixed and
			// openrouter/auto lets the router choose.
			case "openrouter" -> buildOpenRouterModel(apiKey, baseUrl, modelName, CONNECT_TIMEOUT, tuning,
				http);
			// OpenAI, and the OpenAI-compatible APIs: Gemini's compatibility
			// endpoint, xAI, DeepSeek and Mistral.
			default -> buildOpenAiModel(apiKey, baseUrl, modelName, CONNECT_TIMEOUT, tuning,
				tuning.nativeOptions(), "mistral".equals(provider) ? http.withoutStreamOptions() : http);
		};
	}

	/** OpenRouter's prefix on the ids of Anthropic's models. */
	static final String OPENROUTER_ANTHROPIC = "anthropic/";

	/**
	 * The custom request fields of an OpenRouter call: the caller's
	 * {@code providerOptions}, and for an Anthropic model while caching is on,
	 * Anthropic's top-level automatic {@code cache_control}, which OpenRouter
	 * passes on. Without it OpenRouter caches nothing for Claude; the
	 * OpenAI-format client carries no per-message cache marks. A
	 * {@code cache_control} the caller set is kept (#648).
	 */
	static Map<String, Object> openRouterParameters(String model, ModelTuning tuning) {
		Map<String, Object> options = tuning.nativeOptions();
		if (!tuning.caching() || model == null || !model.startsWith(OPENROUTER_ANTHROPIC)) return options;
		Map<String, Object> out = (options != null) ? new LinkedHashMap<>(options) : new LinkedHashMap<>();
		Map<String, Object> cacheControl = new LinkedHashMap<>();
		cacheControl.put("type", "ephemeral");
		if (!ModelCallOptions.DEFAULT.cacheTtl().equals(tuning.options().cacheTtl())) {
			cacheControl.put("ttl", tuning.options().cacheTtl());
		}
		out.putIfAbsent("cache_control", cacheControl);
		return out;
	}

	// Each model streams (StreamedChatModel), with the provider's ordinary model
	// beside it to read an answer that comes as a plain JSON document, or to ask
	// unstreamed where streaming is refused. The request it is given holds the
	// call's settings already.
	//
	// Request/response logging is disabled by default — these flags would
	// leak full prompts and completions (potentially sensitive user data)
	// to stdout if the langchain4j logger were ever bumped to DEBUG.

	/** A transport that allows any request, for a model built outside a venue's call. */
	private static ModelHttpClientBuilder unguarded() {
		return new ModelHttpClientBuilder(request -> {});
	}

	static StreamedChatModel buildOllamaModel(String baseUrl, String model, Duration timeout, ModelTuning tuning) {
		return buildOllamaModel(baseUrl, model, timeout, tuning, unguarded());
	}

	private static StreamedChatModel buildOllamaModel(String baseUrl, String model, Duration timeout, ModelTuning tuning,
			ModelHttpClientBuilder http) {
		Map<String, Object> providerOptions = tuning.nativeOptions();
		if (providerOptions != null) {
			throw new UnsupportedException("providerOptions are not supported by the Ollama client");
		}
		var builder = OllamaStreamingChatModel.builder()
			.httpClientBuilder(http)
			.baseUrl(baseUrl)
			.logRequests(false)
			.logResponses(false)
			.modelName(model)
			.timeout(timeout);
		if (tuning.temperature() != null) builder = builder.temperature(tuning.temperature());
		if (tuning.topP() != null) builder = builder.topP(tuning.topP());
		return new StreamedChatModel(builder.build(), OllamaChatModel.builder().httpClientBuilder(http)
			.baseUrl(baseUrl).modelName(model).maxRetries(0).build(), http::newCall);
	}

	static StreamedChatModel buildOpenAiModel(String apiKey, String baseUrl, String model, Duration timeout, ModelTuning tuning) {
		return buildOpenAiModel(apiKey, baseUrl, model, timeout, tuning, tuning.nativeOptions(), unguarded());
	}

	private static StreamedChatModel buildOpenRouterModel(String apiKey, String baseUrl, String model, Duration timeout, ModelTuning tuning,
			ModelHttpClientBuilder http) {
		return buildOpenAiModel(apiKey, baseUrl, model, timeout, tuning, openRouterParameters(model, tuning), http);
	}

	/** @param providerOptions custom request fields, sent as they are */
	private static StreamedChatModel buildOpenAiModel(String apiKey, String baseUrl, String model, Duration timeout, ModelTuning tuning,
			Map<String, Object> providerOptions, ModelHttpClientBuilder http) {
		// strictJsonSchema(true) enables OpenAI structured outputs for the
		// response_format path — server-enforced schema conformance on the
		// assistant's text response. This is how typed agent outputs are
		// implemented (see GoalTreeAdapter).
		//
		// strictTools is intentionally NOT enabled. It would force every
		// object in every tool's parameter schema to have additionalProperties:
		// false, which makes polymorphic tool inputs (e.g. agent_request.input
		// or grid_run.input) impossible — strict mode reduces them to {} only.
		// Tool argument validation still happens, just not as strict-mode
		// pre-validation by OpenAI.
		var builder = OpenAiStreamingChatModel.builder()
			.httpClientBuilder(http)
			.apiKey(apiKey)
			.baseUrl(baseUrl)
			.logRequests(false)
			.logResponses(false)
			.modelName(model)
			.timeout(timeout)
			.strictJsonSchema(true);
		if (tuning.temperature() != null) builder = builder.temperature(tuning.temperature());
		if (tuning.topP() != null) builder = builder.topP(tuning.topP());
		if (providerOptions != null) builder = builder.customParameters(providerOptions);
		return new StreamedChatModel(builder.build(), OpenAiChatModel.builder().httpClientBuilder(http)
			.apiKey(apiKey).baseUrl(baseUrl).modelName(model).strictJsonSchema(true).maxRetries(0).build(), http::newCall);
	}

	static StreamedChatModel buildAnthropicModel(String apiKey, String baseUrl, String model, Duration timeout, ModelTuning tuning) {
		return buildAnthropicModel(apiKey, baseUrl, model, timeout, tuning, null);
	}

	/**
	 * Anthropic carries structured output as {@code output_config.format}, the
	 * same object as native options such as {@code output_config.effort}. The
	 * response format is therefore fixed on the model, where it can be merged
	 * with a caller's {@code providerOptions.output_config} — LangChain4j
	 * would otherwise serialise both as separate top-level {@code output_config}
	 * keys. {@link #callModel} leaves it off the request for this provider.
	 * Plain JSON mode (no schema) has no Anthropic equivalent and is dropped.
	 */
	static StreamedChatModel buildAnthropicModel(String apiKey, String baseUrl, String model, Duration timeout,
			ModelTuning tuning, ResponseFormat responseFormat) {
		return buildAnthropicModel(apiKey, baseUrl, model, timeout, tuning, responseFormat, unguarded());
	}

	private static StreamedChatModel buildAnthropicModel(String apiKey, String baseUrl, String model, Duration timeout,
			ModelTuning tuning, ResponseFormat responseFormat,
			ModelHttpClientBuilder http) {
		Map<String, Object> providerOptions = tuning.nativeOptions();
		if (providerOptions != null && (providerOptions.containsKey("compaction")
				|| String.valueOf(providerOptions.get("context_management")).contains("compact_20260112"))) {
			throw new UnsupportedException("compaction" + ModelCallOptions.UPSTREAM_REQUIRED);
		}
		// Thinking blocks are bound only under adaptive thinking: Anthropic refuses
		// block_binding beside any other type (Sonnet 5.5's between_tools, Haiku
		// 5.5's disabled), so a caller that turns thinking off keeps its setting.
		boolean bindThinking = false;
		if (!"provider".equals(tuning.options().thinkingPrefixMismatch())) {
			Map<String, Object> thinking = new LinkedHashMap<>();
			if (providerOptions != null && providerOptions.get("thinking") instanceof Map<?, ?> configured) {
				configured.forEach((k, v) -> thinking.put(String.valueOf(k), v));
			}
			thinking.putIfAbsent("type", "adaptive");
			if ("adaptive".equals(thinking.get("type"))) {
				Map<String, Object> binding = new LinkedHashMap<>();
				if (thinking.get("block_binding") instanceof Map<?, ?> configured) {
					configured.forEach((k, v) -> binding.put(String.valueOf(k), v));
				}
				// Explicit native settings may already be stored on an agent.
				// Model defaults must not replace that caller-selected policy.
				binding.putIfAbsent("prefix_mismatch_behavior", "drop".equals(tuning.options().thinkingPrefixMismatch()) ? "drop_block" : "error");
				thinking.put("block_binding", binding);
				providerOptions = providerOptions == null ? new LinkedHashMap<>() : new LinkedHashMap<>(providerOptions);
				providerOptions.put("thinking", thinking);
				bindThinking = true;
			}
		}
		if (responseFormat != null && responseFormat.jsonSchema() == null) responseFormat = null;
		if (responseFormat != null && providerOptions != null
				&& providerOptions.get(ANTHROPIC_OUTPUT_CONFIG) instanceof Map<?, ?> outputConfig) {
			Map<String, Object> merged = new LinkedHashMap<>();
			outputConfig.forEach((k, v) -> merged.put(String.valueOf(k), v));
			// The mapper LangChain4j itself uses for output_config.format, so
			// both routes send the same schema (additionalProperties: false).
			merged.put("format", Map.of("type", "json_schema",
				"schema", AnthropicMapper.toAnthropicSchema(responseFormat.jsonSchema().rootElement())));
			providerOptions = new LinkedHashMap<>(providerOptions);
			providerOptions.put(ANTHROPIC_OUTPUT_CONFIG, merged);
			responseFormat = null;
		}
		AnthropicStreamingChatModel.AnthropicStreamingChatModelBuilder builder = AnthropicStreamingChatModel.builder()
			.httpClientBuilder(http)
			.apiKey(apiKey)
			.baseUrl(baseUrl)
			.logRequests(false)
			.logResponses(false)
			.modelName(model)
			.timeout(timeout)
			// Anthropic prompt caching is explicit opt-in: mark the system
			// prompt and tool definitions with cache_control (the assembler
			// keeps both stable across calls), and the caller's cacheMarks
			// place the conversation breakpoints — see toChatMessages.
			.cacheSystemMessages(tuning.caching())
			.cacheTools(tuning.caching())
			.cacheTtl(tuning.options().cacheTtl())
			.cacheAutomatically(tuning.caching() && tuning.options().automaticCaching())
			.midConversationSystemMessages(tuning.options().nativeSystemMessages())
			// Thinking is provider continuation state, not assistant content.
			// Ask LangChain4j to retain it so all assistant replies can persist and
			// replay it; providers/models that return none add no state at all.
			.returnThinking(true)
			.sendThinking(true);
		if (bindThinking) builder.beta(ModelCallOptions.BINDING_BETA);
		// Anthropic requires max_tokens on every request. Built-in provider and
		// model operations declare an overridable operation.default; requiring the
		// effective value here also keeps authored operations from silently falling
		// through to langchain4j's hidden 1024-token default (#391).
		if (tuning.maxTokens() == null) {
			throw new ConfigurationException("Anthropic requires an effective maxTokens; "
				+ "declare operation.default.maxTokens or supply maxTokens in the call");
		}
		builder = builder.maxTokens(tuning.maxTokens());
		if (tuning.temperature() != null) builder = builder.temperature(tuning.temperature());
		if (tuning.topP() != null) builder = builder.topP(tuning.topP());
		if (responseFormat != null) builder = builder.responseFormat(responseFormat);
		if (providerOptions != null) builder = builder.customParameters(providerOptions);
		return new StreamedChatModel(builder.build(), AnthropicChatModel.builder().httpClientBuilder(http)
			.apiKey(apiKey).baseUrl(baseUrl).modelName(model).maxTokens(tuning.maxTokens()).returnThinking(true).maxRetries(0).build(), http::newCall);
	}

	// ========== API key resolution ==========

	// ========== Provider/model discovery (langchain:models) ==========

	/**
	 * {@code langchain:models} is a view over {@code v/models/}. The catalog is
	 * authoritative; this method only adds caller-relative readiness and the
	 * live set reported by Ollama.
	 */
	private ACell handleModels(RequestContext ctx, ACell input) {
		AString filter = RT.ensureString(RT.getIn(input, "provider"));
		AVector<ACell> providers = Vectors.empty();
		for (Map.Entry<String, List<ModelDefinition>> group : catalogModels(ctx).entrySet()) {
			String providerName = group.getKey();
			if (filter != null && !filter.toString().equals(providerName)) continue;
			providers = providers.conj(providerEntry(providerName, group.getValue(), ctx));
		}
		return Maps.of(K_PROVIDERS, providers);
	}

	private static final class ModelDefinition {
		final AMap<AString, ACell> meta;
		final List<String> paths = new ArrayList<>();
		ModelDefinition(AMap<AString, ACell> meta, String path) {
			this.meta = meta;
			this.paths.add(path);
		}
	}

	private Map<String, List<ModelDefinition>> catalogModels(RequestContext ctx) {
		AMap<AString, ACell> root = RT.ensureMap(engine.resolvePath(Strings.create("v/models"), ctx));
		Map<String, LinkedHashMap<Hash, ModelDefinition>> grouped = new LinkedHashMap<>();
		if (root != null) collectModels(root, "", grouped);
		Map<String, List<ModelDefinition>> result = new LinkedHashMap<>();
		for (var entry : grouped.entrySet()) {
			List<ModelDefinition> definitions = new ArrayList<>(entry.getValue().values());
			for (ModelDefinition definition : definitions) definition.paths.sort(String::compareTo);
			definitions.sort((a, b) -> a.paths.get(0).compareTo(b.paths.get(0)));
			result.put(entry.getKey(), definitions);
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private static void collectModels(AMap<AString, ACell> node, String relative,
			Map<String, LinkedHashMap<Hash, ModelDefinition>> grouped) {
		if (node.get(Fields.OPERATION) != null) {
			int slash = relative.indexOf('/');
			if (slash <= 0) return;
			String provider = relative.substring(0, slash);
			String path = "v/models/" + relative;
			Hash hash = Asset.fromMeta(node).getID();
			ModelDefinition definition = grouped
				.computeIfAbsent(provider, ignored -> new LinkedHashMap<>())
				.get(hash);
			if (definition == null) {
				definition = new ModelDefinition(node, path);
				grouped.get(provider).put(hash, definition);
			} else {
				definition.paths.add(path);
			}
			return;
		}
		for (var entry : node.entrySet()) {
			if (!(entry.getValue() instanceof AMap)) continue;
			String next = relative.isEmpty() ? entry.getKey().toString()
				: relative + "/" + entry.getKey();
			collectModels((AMap<AString, ACell>) entry.getValue(), next, grouped);
		}
	}

	private AMap<AString, ACell> providerEntry(String providerName,
			List<ModelDefinition> definitions, RequestContext ctx) {
		AMap<AString, ACell> firstFacet = Models.modelFacet(definitions.get(0).meta);
		AString providerRef = RT.ensureString(firstFacet.get(Models.K_MODEL_PROVIDER));
		Asset provider = (providerRef != null) ? engine.resolveAsset(providerRef, ctx) : null;
		AMap<AString, ACell> providerMeta = (provider != null) ? provider.meta() : definitions.get(0).meta;
		AMap<AString, ACell> providerFacet = Models.modelFacet(providerMeta);

		AVector<ACell> ids = Vectors.empty();
		AVector<ACell> entries = Vectors.empty();
		for (ModelDefinition definition : definitions) {
			AMap<AString, ACell> facet = Models.modelFacet(definition.meta);
			AString id = RT.ensureString(facet.get(Models.K_MODEL_ID));
			if (id == null) continue;
			String canonical = "v/models/" + providerName + "/" + id;
			String primary = definition.paths.contains(canonical) ? canonical : definition.paths.get(0);
			ids = ids.conj(id);
			AMap<AString, ACell> item = Maps.of(
				Fields.OP, Strings.create(primary),
				Fields.ID, id,
				Fields.NAME, definition.meta.get(Fields.NAME));
			ACell tags = facet.get(K_TAGS);
			if (tags != null) item = item.assoc(K_TAGS, tags);
			try {
				AMap<AString, ACell> profile = AbstractLLMAdapter.resolveModel(engine,
					Asset.fromMeta(definition.meta), null, null, ctx).executionProfile();
				ACell options = profile.get(Models.K_OPTIONS);
				ACell budget = profile.get(AbstractLLMAdapter.K_BUDGET);
				if (options != null) item = item.assoc(Models.K_OPTIONS, options);
				if (budget != null) item = item.assoc(AbstractLLMAdapter.K_BUDGET, budget);
			} catch (RuntimeException e) {
				// The definition remains discoverable even if its provider is broken.
			}
			if (definition.paths.size() > 1) {
				AVector<ACell> aliases = Vectors.empty();
				for (String path : definition.paths) if (!path.equals(primary)) aliases = aliases.conj(Strings.create(path));
				item = item.assoc(Strings.intern("aliases"), aliases);
			}
			entries = entries.conj(item);
		}

		AString defaultPath = RT.ensureString(providerFacet.get(Fields.DEFAULT));
		AMap<AString, ACell> recommended = RT.ensureMap(providerFacet.get(K_RECOMMENDED));
		AString keySecret = RT.ensureString(RT.getIn(providerMeta, Fields.OPERATION, "secretKey"));
		boolean ready = keySecret == null;
		if (keySecret != null) {
			try {
				ready = engine.resolveSecret(keyReference(providerMeta), ctx, keyDestination(providerMeta)) != null;
			} catch (RuntimeException e) {
				ready = false;
			}
		}

		AMap<AString, ACell> entry = Maps.of(
			Fields.OP, (providerRef != null) ? providerRef : Strings.create("v/ops/langchain/" + providerName),
			K_PROVIDER, Strings.create(providerName),
			Strings.intern("ready"), CVMBool.create(ready),
			K_MODELS, ids,
			Strings.intern("entries"), entries,
			Models.K_MODEL_FACET, providerFacet);
		if (keySecret != null) entry = entry.assoc(Strings.intern("keySecret"), keySecret);
		if (defaultPath != null) {
			entry = entry.assoc(Fields.DEFAULT, defaultPath)
				.assoc(Strings.intern("defaultModel"), modelIdFromPath(providerName, defaultPath));
		}
		if (recommended != null) {
			entry = entry.assoc(K_RECOMMENDED, recommended)
				.assoc(Strings.intern("recommendations"), modelIdsFromPaths(providerName, recommended));
		}
		AString adapter = RT.ensureString(RT.getIn(providerMeta, Fields.OPERATION, "adapter"));
		if (adapter != null && "langchain:ollama".equals(adapter.toString())) {
			for (var status : ollamaStatus(ctx).entrySet()) entry = entry.assoc(status.getKey(), status.getValue());
		}
		return entry;
	}

	private static AString modelIdFromPath(String provider, AString path) {
		String prefix = "v/models/" + provider + "/";
		String value = path.toString();
		return Strings.create(value.startsWith(prefix) ? value.substring(prefix.length()) : value);
	}

	private static AMap<AString, ACell> modelIdsFromPaths(String provider, AMap<AString, ACell> paths) {
		AMap<AString, ACell> ids = Maps.empty();
		for (var entry : paths.entrySet()) {
			AString path = RT.ensureString(entry.getValue());
			if (path != null) ids = ids.assoc(entry.getKey(), modelIdFromPath(provider, path));
		}
		return ids;
	}

	/** One client for every Ollama probe: each client holds a selector thread for its lifetime. */
	private static final java.net.http.HttpClient OLLAMA_PROBE = java.net.http.HttpClient.newBuilder()
		.connectTimeout(java.time.Duration.ofSeconds(2)).build();

	/** Live Ollama reachability and installed models; catalog definitions stay authoritative. */
	private AMap<AString, ACell> ollamaStatus(RequestContext ctx) {
		AMap<AString, ACell> adapterCfg = engine.adapterConfig("langchain");
		String url = resolveOllamaUrl(null, adapterCfg, System.getenv("OLLAMA_BASE_URL"));
		AVector<ACell> models = Vectors.empty();
		boolean ready = false;
		String note = null;
		try {
			java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
					java.net.URI.create(url + "/api/tags"))
				.timeout(java.time.Duration.ofSeconds(3)).GET().build();
			engine.requireOutboundHttp(ctx, req.method(), req.uri().toString(), url);
			java.net.http.HttpResponse<String> resp = OLLAMA_PROBE.send(req,
				java.net.http.HttpResponse.BodyHandlers.ofString());
			if (resp.statusCode() == 200) {
				ready = true;
				ACell parsed = convex.core.util.JSON.parse(resp.body());
				AVector<ACell> tags = RT.ensureVector(RT.getIn(parsed, "models"));
				if (tags != null) {
					for (long i = 0; i < tags.count(); i++) {
						AString name = RT.ensureString(RT.getIn(tags.get(i), "name"));
						if (name != null) models = models.conj(name);
					}
				}
			} else {
				note = "HTTP " + resp.statusCode() + " from " + url;
			}
		} catch (AuthException e) {
			note = e.getMessage();
		} catch (Exception e) {
			note = "unreachable at " + url + " — venue knob: adapters.langchain.ollamaUrl";
		}
		AMap<AString, ACell> entry = Maps.of(
			Strings.intern("url"), Strings.create(url),
			Strings.intern("ready"), ready ? CVMBool.TRUE : CVMBool.FALSE,
			Strings.intern("installedModels"), models);
		if (note != null) entry = entry.assoc(Strings.intern("note"), Strings.create(note));
		return entry;
	}

	/**
	 * The API key for a call: the caller's {@code apiKey} (a literal, or a
	 * reference resolved under the caller's authority for {@code destination}),
	 * else the operation's default key reference ({@link #keyReference}).
	 * A reference that does not resolve yields no value rather than the literal:
	 * "/s/foo" sent as an API key produces a misleading 401 from the provider
	 * (see #91).
	 */
	ApiKey resolveApiKey(AMap<AString, ACell> meta, ACell input, RequestContext ctx, String destination) {
		AString apiKeyParam = RT.ensureString(RT.getIn(input, "apiKey"));
		if (apiKeyParam != null && !Engine.isSecretRef(apiKeyParam.toString())) {
			return new ApiKey(apiKeyParam.toString(), false);
		}
		String ref = (apiKeyParam != null) ? apiKeyParam.toString() : keyReference(meta);
		if (ref == null) return new ApiKey(null, false);
		return new ApiKey(engine.resolveSecret(ref, ctx, destination), engine.isOperatorSecretRef(ref, ctx));
	}

	/**
	 * An API key for a call, and whether it is the operator's: provisioned in
	 * the venue's or the public store rather than supplied by the caller. A
	 * key the provider refuses is then the operator's to fix, or the caller's.
	 */
	record ApiKey(String value, boolean operators) {
		ApiKey {
			value = cleanKey(value);
		}

		@Override
		public String toString() {
			return "ApiKey[operators=" + operators + "]";   // never the value
		}
	}

	/**
	 * A key without the byte-order mark and surrounding whitespace that an
	 * editor or a paste adds. Neither can be part of a real key, and either
	 * makes the {@code Authorization} header invalid (security#65).
	 */
	static String cleanKey(String key) {
		if (key == null) return null;
		String cleaned = key.strip();
		while (cleaned.startsWith("\uFEFF")) cleaned = cleaned.substring(1).strip();
		return cleaned;
	}

	/** The operation's default key reference, {@code s/<operation.secretKey>}:
	 *  the caller's own secret of that conventional name, or null when the
	 *  operation names none. */
	static String keyReference(AMap<AString, ACell> meta) {
		AString secretKey = RT.ensureString(RT.getIn(meta, Fields.OPERATION, "secretKey"));
		return (secretKey != null) ? "s/" + secretKey : null;
	}

	/** Where a call that names no url of its own sends the key: the
	 *  operation's default url, else its provider's own endpoint. */
	static String keyDestination(AMap<AString, ACell> meta) {
		AString url = RT.ensureString(RT.getIn(meta, Fields.OPERATION, Fields.DEFAULT, Fields.URL));
		if (url != null) return covia.utils.HTTPURLs.normalize(url.toString()).toString();
		String subOp = getSubOperation(meta);
		return (subOp == null) ? null : defaultBaseUrl(subOp.split(":", 2)[0]);
	}

	/** The provider's own endpoint, used when the caller names no url. */
	static String defaultBaseUrl(String provider) {
		return switch (provider) {
			case "ollama" -> "http://localhost:11434";
			case "openai" -> "https://api.openai.com/v1";
			case "anthropic" -> "https://api.anthropic.com/v1/";
			case "gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai/";
			case "xai" -> "https://api.x.ai/v1";
			case "deepseek" -> "https://api.deepseek.com/v1";
			case "mistral" -> "https://api.mistral.ai/v1";
			case "openrouter" -> "https://openrouter.ai/api/v1";
			default -> null;
		};
	}

	/**
	 * A url the caller named is an outbound target like any other: it passes
	 * the venue's SSRF guard. Which key may travel to it is the secret's
	 * owner's decision, enforced where the key is resolved.
	 *
	 * @param ctx The caller that named the url
	 * @return null when the url may be used, otherwise the reason it may not
	 */
	String checkUrl(RequestContext ctx, AString urlParam) {
		if (urlParam == null) return null;
		String url = urlParam.toString();
		try {
			engine.requireSafeUrl(ctx, url);
		} catch (InvalidInputException e) {
			return e.getMessage();
		}
		return null;
	}
	// ========== LLM invocation ==========

	/**
	 * Calls the LLM with messages, optional tool definitions, and optional response format.
	 * Returns an assistant message map: {role, content?, toolCalls?}.
	 *
	 * <p>Provider-aware structured output (#81): callers request structured
	 * output uniformly via {@code responseFormat}; THIS is the layer that
	 * picks the mechanism. Most providers take it on the request; Anthropic
	 * has it fixed on the model ({@link #responseFormatOnModel}) — same
	 * contract, different plumbing, so flipping providers is transparent to
	 * agents and harnesses.</p>
	 *
	 * <p>A response that holds no answer fails the call ({@link ProviderStop}).</p>
	 *
	 * @param responseFormatCell Response format: null (default text), "json" or "text" string,
	 *        or a map {@code {name: "...", schema: {type: "object", ...}}} for strict schema mode
	 * @param emptyResponse How a response that says nothing after a normal stop is
	 *        read: the model's {@code emptyResponse} option
	 */
	static ACell callModel(String provider, String modelName, ChatModel model, AVector<ACell> messages,
			AVector<ACell> tools, ACell responseFormatCell, Set<Long> cacheMarks) {
		return callModel(provider, modelName, model, messages, tools, responseFormatCell, cacheMarks,
			ModelCallOptions.DEFAULT.emptyResponse());
	}

	/**
	 * The provider's answer. langchain4j's Anthropic and Ollama mappers read the
	 * answer's content without checking that it has any, so one that holds none,
	 * such as only an {@code error}, reaches here as a
	 * {@code NullPointerException} (MODELS.md §5.3).
	 */
	private static ChatResponse answer(String provider, String modelName, java.util.function.Supplier<ChatResponse> call) {
		try {
			return call.get();
		} catch (NullPointerException e) {
			ResponseException failure = new ResponseException(ProviderStop.NO_ANSWER.formatted(provider, modelName, ""));
			failure.initCause(e);
			throw failure;
		}
	}

	static ACell callModel(String provider, String modelName, ChatModel model, AVector<ACell> messages,
			AVector<ACell> tools, ACell responseFormatCell, Set<Long> cacheMarks, String emptyResponse) {
		List<ChatMessage> chatMessages = toChatMessages(messages, cacheMarks, provider, modelName);
		ResponseFormat responseFormat = toResponseFormat(responseFormatCell);

		if (responseFormatOnModel(provider)) {
			// Already fixed on the model (see buildAnthropicModel)
			responseFormat = null;
		}

		log.debug("LLM call: {} messages, {} tools", chatMessages.size(),
			(tools != null) ? tools.count() : 0);
		for (int i = 0; i < chatMessages.size(); i++) {
			log.debug("  msg[{}]: {}", i, chatMessages.get(i));
		}

		boolean hasTools = tools != null && tools.count() > 0;
		boolean cacheTail = cachesTailAutomatically(provider, messages, cacheMarks);
		boolean needsRequest = hasTools || responseFormat != null || cacheTail;
		ChatResponse response;
		if (needsRequest) {
			ChatRequest.Builder builder = ChatRequest.builder().messages(chatMessages);
			if (hasTools && "openai".equals(provider) && isOpenAiReasoningModel(modelName)) {
				// OpenAI rejects function tools together with a reasoning
				// effort on /v1/chat/completions for the gpt-5.x family
				// ("Function tools with reasoning_effort are not supported
				// for <model> in /v1/chat/completions. To use function
				// tools, use /v1/responses or set reasoning_effort to
				// 'none'.") langchain4j's OpenAiChatModel never sets
				// reasoning_effort itself, but the API defaults it to a
				// non-'none' value server-side whenever it's omitted — so an
				// explicit 'none' here is required, not just a fallback.
				// Scoped to hasTools: a tool-free turn keeps the provider's
				// default reasoning effort.
				OpenAiChatRequestParameters.Builder paramsBuilder = OpenAiChatRequestParameters.builder()
					.toolSpecifications(toToolSpecifications(tools))
					.reasoningEffort("none");
				if (responseFormat != null) paramsBuilder.responseFormat(responseFormat);
				builder.parameters(paramsBuilder.build());
			} else {
				if (cacheTail) {
					builder.parameters(AnthropicChatRequestParameters.builder().cacheAutomatically(true).build());
				}
				if (hasTools) {
					builder.toolSpecifications(toToolSpecifications(tools));
				}
				if (responseFormat != null) {
					builder.responseFormat(responseFormat);
				}
			}
			ChatRequest request = builder.build();
			response = answer(provider, modelName, () -> model.chat(request));
		} else {
			response = answer(provider, modelName, () -> model.chat(chatMessages));
		}

		log.debug("LLM response: text='{}', toolCalls={}",
			response.aiMessage().text(),
			response.aiMessage().hasToolExecutionRequests()
				? response.aiMessage().toolExecutionRequests() : "none");

		ProviderStop stop = ProviderStop.of(response);
		ACell reply = toAssistantMessage(response, provider, modelName, stop);
		ResponseException noAnswer = stop.noAnswer(provider, modelName, reply, emptyResponse);
		if (noAnswer != null) throw noAnswer;
		return reply;
	}

	// ========== Provider-aware structured output (#81) ==========

	/** The provider {@code output_config} object, shared by structured output and effort. */
	private static final String ANTHROPIC_OUTPUT_CONFIG = "output_config";

	/**
	 * Providers whose response format is fixed on the model at build time
	 * rather than set per request (see {@link #buildAnthropicModel}). Forced
	 * tool choice is not an option there: current Claude models reject it.
	 */
	static boolean responseFormatOnModel(String provider) {
		return "anthropic".equals(provider);
	}

	/**
	 * OpenAI's gpt-5.x family are reasoning models: {@code /v1/chat/completions}
	 * defaults their reasoning effort to a non-'none' value whenever the
	 * request omits it, which OpenAI rejects together with function tools
	 * (see the {@code reasoningEffort("none")} call site in {@link #callModel}).
	 * Every model this adapter's catalog recommends for {@code provider:
	 * "openai"} is gpt-5.x (openai.json / HostedProvider "openai"); this check
	 * is deliberately scoped to that prefix rather than applied to every
	 * openai-compatible provider, since {@code reasoning_effort} is an
	 * OpenAI-specific field an arbitrary compatible endpoint (or an older,
	 * non-reasoning model a caller names explicitly) may reject outright.
	 */
	static boolean isOpenAiReasoningModel(String modelName) {
		return modelName != null && modelName.toLowerCase(java.util.Locale.ROOT).startsWith("gpt-5");
	}

	// ========== Response conversion ==========

	/**
	 * Builds an assistant message map from a full ChatResponse. Includes
	 * {@code tokens: {input, output, total, cacheRead?, cacheWrite?}},
	 * {@code finishReason} and {@code providerFinishReason} when the provider
	 * reports them ({@link ProviderStop}). The cache counts are what prompt
	 * caching is costing and saving — present only when the provider reports
	 * them (Anthropic).
	 */
	static ACell toAssistantMessage(ChatResponse response) {
		return toAssistantMessage(response, null, null);
	}

	/** Provider-aware form: attaches optional continuation state when the
	 * matching provider returned continuation state for an assistant reply. */
	static ACell toAssistantMessage(ChatResponse response, String provider, String modelName) {
		return toAssistantMessage(response, provider, modelName, ProviderStop.of(response));
	}

	@SuppressWarnings("unchecked")
	private static ACell toAssistantMessage(ChatResponse response, String provider, String modelName,
			ProviderStop stop) {
		AMap<AString, ACell> msg = (AMap<AString, ACell>)
			toAssistantMessage(response.aiMessage(), provider, modelName);

		TokenUsage usage = response.tokenUsage();
		if (usage != null) {
			AMap<AString, ACell> tokens = Maps.empty();
			Integer in = usage.inputTokenCount();
			Integer out = usage.outputTokenCount();
			Integer tot = usage.totalTokenCount();
			if (in != null)  tokens = tokens.assoc(K_INPUT,  CVMLong.create(in));
			if (out != null) tokens = tokens.assoc(K_OUTPUT, CVMLong.create(out));
			if (tot != null) tokens = tokens.assoc(K_TOTAL,  CVMLong.create(tot));
			if (usage instanceof AnthropicTokenUsage cached) {
				Integer read = cached.cacheReadInputTokens();
				Integer write = cached.cacheCreationInputTokens();
				if (read != null && read > 0) tokens = tokens.assoc(Fields.CACHE_READ, CVMLong.create(read));
				if (write != null && write > 0) tokens = tokens.assoc(Fields.CACHE_WRITE, CVMLong.create(write));
			}
			if (tokens.count() > 0) msg = msg.assoc(K_TOKENS, tokens);
		}

		if (stop.finishReason != null) msg = msg.assoc(Fields.FINISH_REASON, stop.finishReason);
		if (stop.providerValue != null) msg = msg.assoc(Fields.PROVIDER_FINISH_REASON, stop.providerValue);
		// Diagnostic fields do not yet have typed SDK accessors. The SDK owns
		// transport and all message parsing; read only this report from its public
		// raw-response metadata so prefix-drop policies remain observable.
		if (response.metadata() instanceof AnthropicChatResponseMetadata) {
			ACell raw = RawResponse.of(response);
			ACell transformations = RT.getIn(raw, "input_transformations");
			if (transformations != null) msg = msg.assoc(Strings.intern("inputTransformations"), transformations);
			AMap<AString, ACell> tokens = RT.ensureMap(msg.get(K_TOKENS));
			if (tokens == null) tokens = Maps.empty();
			// The SDK does not yet expose TTL-specific creation counters. Preserve
			// provider measurements; never infer the split from the requested TTL.
			CVMLong fiveMinutes = RT.ensureLong(RT.getIn(raw, "usage", "cache_creation", "ephemeral_5m_input_tokens"));
			CVMLong oneHour = RT.ensureLong(RT.getIn(raw, "usage", "cache_creation", "ephemeral_1h_input_tokens"));
			if (fiveMinutes != null && fiveMinutes.longValue() >= 0) tokens = tokens.assoc(Fields.CACHE_WRITE_5M, fiveMinutes);
			if (oneHour != null && oneHour.longValue() >= 0) tokens = tokens.assoc(Fields.CACHE_WRITE_1H, oneHour);
			if (!tokens.isEmpty()) msg = msg.assoc(K_TOKENS, tokens);
		}

		return msg;
	}

	/**
	 * Converts a LangChain4j AiMessage to a Convex assistant message map.
	 */
	static ACell toAssistantMessage(AiMessage ai) {
		return toAssistantMessage(ai, null, null);
	}

	@SuppressWarnings("unchecked")
	static ACell toAssistantMessage(AiMessage ai, String provider, String modelName) {
		AMap<AString, ACell> msg = Maps.of(K_ROLE, ROLE_ASSISTANT);

		// Text content (strip <think> tags)
		String text = ai.text();
		if (text != null) {
			text = stripThinkTags(text);
			msg = msg.assoc(K_CONTENT, Strings.create(text));
		}

		// Tool calls
		if (ai.hasToolExecutionRequests()) {
			AVector<ACell> toolCalls = Vectors.empty();
			for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
				AMap<AString, ACell> tc = Maps.of(
					K_NAME, Strings.create(req.name()),
					K_ARGUMENTS, ToolCallArguments.canonicalOrRaw(
						req.arguments() == null ? null : Strings.create(req.arguments()))
				);
				if (req.id() != null) {
					tc = tc.assoc(K_ID, ToolCallIds.normalise(Strings.create(req.id())));
				}
				toolCalls = toolCalls.conj(tc);
			}
			msg = msg.assoc(K_TOOL_CALLS, toolCalls);
		}

		AMap<AString, ACell> providerState = ProviderState.capture(provider, modelName, ai);
		if (providerState != null) msg = msg.assoc(Fields.PROVIDER_STATE, providerState);

		return msg;
	}

	/**
	 * Strips {@code <think>...</think>} tags from model output.
	 */
	static String stripThinkTags(String text) {
		if (text == null) return null;
		if (text.contains("</think>")) {
			int end = text.lastIndexOf("</think>");
			text = text.substring(end + 8).trim();
		}
		return text;
	}

	// ========== Message conversion ==========

	/**
	 * Returns the LangChain/provider view of a message vector.
	 *
	 * <p>LangChain4j models tool results as text, whereas Covia keeps structured
	 * operation results typed in canonical agent turns. Tool messages carrying
	 * structured content are copied; absent text is rendered as JSON, and the
	 * provider copy drops the structured field. The input vector and its maps
	 * are never mutated. Conversion happens before the provider worker is
	 * started because handing the nested Convex value to that worker triggered
	 * the collection-result stall reported in #334.</p>
	 */
	@SuppressWarnings("unchecked")
	static AVector<ACell> serialiseToolResultsForProvider(AVector<ACell> messages) {
		AVector<ACell> result = messages;
		for (long i = 0; i < messages.count(); i++) {
			ACell entry = messages.get(i);
			if (!(entry instanceof AMap)) continue;
			AString role = RT.ensureString(RT.getIn(entry, K_ROLE));
			if (!ROLE_TOOL.equals(role)) continue;
			ACell structured = RT.getIn(entry, K_STRUCTURED_CONTENT);
			if (structured == null) continue;

			AMap<AString, ACell> providerEntry = (AMap<AString, ACell>) entry;
			if (RT.getIn(entry, K_CONTENT) == null) {
				providerEntry = providerEntry.assoc(K_CONTENT, JSON.print(structured));
			}
			providerEntry = providerEntry.dissoc(K_STRUCTURED_CONTENT);
			result = result.assoc(i, providerEntry);
		}
		return result;
	}

	/**
	 * Whether an assistant turn says nothing: no text and no tool calls, as when
	 * a provider refuses with an empty reply. The turn stays in the conversation
	 * as the agent's (AGENT_SESSIONS.md), but providers reject an empty
	 * assistant message, so it is never sent.
	 */
	static boolean saysNothing(ACell message) {
		if (!ROLE_ASSISTANT.equals(RT.getIn(message, K_ROLE))) return false;
		if (RT.getIn(message, K_TOOL_CALLS) instanceof AVector<?> calls && calls.count() > 0) return false;
		AString content = RT.ensureString(RT.getIn(message, K_CONTENT));
		return content == null || content.toString().isBlank();
	}

	/**
	 * The messages a provider is sent: every turn with text, tools or supported
	 * continuation state for the selected provider/model. A cache mark on a left-out turn moves to the
	 * message before it, which ends the same prefix. System placement runs on
	 * the result, so a late system message is placed against a turn that is sent.
	 */
	static NormalisedMessages withoutSilentTurns(AVector<ACell> messages, Set<Long> cacheMarks) {
		return withoutSilentTurns(messages, cacheMarks, null, null);
	}

	static NormalisedMessages withoutSilentTurns(AVector<ACell> messages, Set<Long> cacheMarks,
			String provider, String model) {
		AVector<ACell> out = Vectors.empty();
		Set<Long> marks = new java.util.LinkedHashSet<>();
		for (long i = 0; i < messages.count(); i++) {
			ACell message = messages.get(i);
			boolean marked = cacheMarks.contains(i);
			if (saysNothing(message)) {
				AiMessage empty = AiMessage.builder().build();
				if (ProviderState.restore(provider, model,
						RT.getIn(message, Fields.PROVIDER_STATE), empty) == empty) {
					if (marked && !out.isEmpty()) marks.add(out.count() - 1);
					continue;
				}
			}
			if (marked) marks.add(out.count());
			out = out.conj(message);
		}
		return new NormalisedMessages(out, marks);
	}

	/** The {@code model.options.systemMessages} key: how the provider takes system content. */
	static final AString OPT_SYSTEM_MESSAGES = Strings.intern("systemMessages");
	static final AString SYSTEM_MESSAGES_SINGLE = Strings.intern("single");
	static final AString SYSTEM_MESSAGES_NONE = Strings.intern("none");

	/**
	 * The edge's half of the role rule (AGENT_CONTEXT.md §3.2.1, §3.5), for the
	 * provider's declared {@code systemMessages}:
	 * <ul>
	 *   <li>{@code "multiple"} (or undeclared): messages pass through — the
	 *       provider keeps a system message wherever it is placed.</li>
	 *   <li>{@code "single"}: the leading run of system messages stays system
	 *       (the client coalesces it into the provider's one system parameter);
	 *       any system message after the conversation has begun is wrapped as a
	 *       system element. When immediately followed by a text user turn it is
	 *       prepended to that turn, preserving provenance without creating a
	 *       synthetic user turn; otherwise it remains a standalone user message.
	 *       Nothing is hoisted into the cached head or moved out of sequence.</li>
	 *   <li>{@code "none"}: as {@code "single"}, with the leading run folded
	 *       into the first user message.</li>
	 * </ul>
	 * Never reorders, never drops, never adds content of its own.
	 */
	@SuppressWarnings("unchecked")
	static AVector<ACell> normaliseSystemMessages(AVector<ACell> messages, String systemMode, AString dialect) {
		return normaliseSystemMessages(messages, Set.of(), systemMode, dialect).messages();
	}

	/** Provider messages together with cache marks translated from canonical
	 * message indices to the corresponding provider-message indices. */
	static record NormalisedMessages(AVector<ACell> messages, Set<Long> cacheMarks) {}

	/** Retains the instruction role while placing each batch of late system
	 * messages after its user/tool-result turn, as required by Anthropic. A
	 * batch with no such turn before the next assistant turn or the end, such
	 * as context an agent pins again after its compaction summary, takes the
	 * portable form in place: one user message of {@code [system: …]} elements
	 * in {@code dialect}. The SDK handles the native wire representation.
	 * Canonical history is untouched.
	 *
	 * <p>A cache mark on a late system message sent natively stays on it only
	 * when it ends the request where it was placed, for the call to carry
	 * ({@link #cachesTailAutomatically}); otherwise it goes to the message
	 * before it in the caller's order, never forward onto a turn it was moved
	 * after. A batch in the portable form is a user message and takes the mark
	 * itself. A mark on the leading system messages is dropped: the system
	 * prompt takes its own. */
	static NormalisedMessages normaliseNativeSystemMessages(AVector<ACell> messages, Set<Long> cacheMarks,
			AString dialect) {
		AVector<ACell> out = Vectors.empty();
		List<ACell> pending = new ArrayList<>();
		List<PendingMark> pendingMarks = new ArrayList<>();
		Set<Long> marks = new java.util.LinkedHashSet<>();
		boolean started = false;
		for (long i = 0; i < messages.count(); i++) {
			ACell message = messages.get(i);
			ACell role = RT.getIn(message, K_ROLE);
			if (ROLE_SYSTEM.equals(role) && started) {
				if (cacheMarks.contains(i)) pendingMarks.add(new PendingMark(pending.size(), out.count()));
				pending.add(message);
				continue;
			}
			if (ROLE_ASSISTANT.equals(role) && !pending.isEmpty()) {
				out = flushNativeSystem(out, pending, pendingMarks, marks, false, dialect);
			}
			if (cacheMarks.contains(i) && !ROLE_SYSTEM.equals(role)) marks.add(out.count());
			out = out.conj(message);
			if (!ROLE_SYSTEM.equals(role)) started = true;
		}
		out = flushNativeSystem(out, pending, pendingMarks, marks, true, dialect);
		return new NormalisedMessages(out, marks);
	}

	/** A marked late system message: its place in the pending batch, and how
	 *  many messages had been sent when it arrived. */
	private record PendingMark(int position, long arrival) {}

	/** Sends a pending batch ({@link #appendNativeSystem}) and places its marks
	 *  as {@link #normaliseNativeSystemMessages} describes. */
	private static AVector<ACell> flushNativeSystem(AVector<ACell> out, List<ACell> pending,
			List<PendingMark> pendingMarks, Set<Long> marks, boolean endsRequest, AString dialect) {
		if (pending.isEmpty()) return out;
		long start = out.count();
		boolean inline = takesInlineSystem(out);
		for (PendingMark mark : pendingMarks) {
			if (!inline) {
				marks.add(start);
			} else if (endsRequest && mark.arrival() == start && mark.position() == pending.size() - 1) {
				marks.add(start + mark.position());
			} else if (mark.arrival() > 0) {
				marks.add(mark.arrival() - 1);
			}
		}
		pendingMarks.clear();
		return appendNativeSystem(out, pending, dialect);
	}

	/** Whether Anthropic takes a system message after these: only after a user turn. */
	private static boolean takesInlineSystem(AVector<ACell> messages) {
		ACell preceding = messages.isEmpty() ? null : RT.getIn(messages.get(messages.count() - 1), K_ROLE);
		return ROLE_USER.equals(preceding) || ROLE_TOOL.equals(preceding);
	}

	/**
	 * Whether this Anthropic call carries its last cache mark with the
	 * provider's automatic breakpoint: the request ends in a marked system
	 * message sent inline, which LangChain4j gives no {@code cache_control}.
	 * The automatic breakpoint lands on the request's last block and takes the
	 * place of that mark, so the count of breakpoints is unchanged (#726).
	 */
	static boolean cachesTailAutomatically(String provider, AVector<ACell> messages, Set<Long> cacheMarks) {
		if (!"anthropic".equals(provider) || messages.isEmpty()) return false;
		long last = messages.count() - 1;
		if (!cacheMarks.contains(last) || !ROLE_SYSTEM.equals(RT.getIn(messages.get(last), K_ROLE))) return false;
		for (long i = 0; i < last; i++) {
			if (!ROLE_SYSTEM.equals(RT.getIn(messages.get(i), K_ROLE))) return true;
		}
		return false;   // all system prompt, which takes its own mark
	}

	private static AVector<ACell> appendNativeSystem(AVector<ACell> messages, List<ACell> pending, AString dialect) {
		if (pending.isEmpty()) return messages;
		if (takesInlineSystem(messages)) {
			for (ACell message : pending) messages = messages.conj(message);
		} else {
			// Anthropic takes a system message only after a user turn
			StringBuilder portable = new StringBuilder();
			for (ACell message : pending) {
				AString content = RT.ensureString(RT.getIn(message, K_CONTENT));
				if (portable.length() > 0) portable.append("\n\n");
				portable.append(covia.adapter.agent.Labels.wrapSystem(dialect, content != null ? content.toString() : ""));
			}
			messages = messages.conj(Maps.of(K_ROLE, ROLE_USER, K_CONTENT, Strings.create(portable.toString())));
		}
		pending.clear();
		return messages;
	}

	@SuppressWarnings("unchecked")
	static NormalisedMessages normaliseSystemMessages(AVector<ACell> messages,
			Set<Long> cacheMarks, String systemMode, AString dialect) {
		boolean single = SYSTEM_MESSAGES_SINGLE.toString().equals(systemMode);
		boolean none = SYSTEM_MESSAGES_NONE.toString().equals(systemMode);
		if (!single && !none) return new NormalisedMessages(messages, cacheMarks);

		AVector<ACell> out = Vectors.empty();
		long[] providerIndex = new long[Math.toIntExact(messages.count())];
		java.util.Arrays.fill(providerIndex, -1L);
		java.util.List<Integer> leadingIndices = new java.util.ArrayList<>();
		java.util.List<Integer> pendingLateIndices = new java.util.ArrayList<>();
		StringBuilder leading = new StringBuilder();
		StringBuilder pendingLate = new StringBuilder();
		boolean started = false;
		for (long i = 0; i < messages.count(); i++) {
			ACell entry = messages.get(i);
			AString role = RT.ensureString(RT.getIn(entry, K_ROLE));
			if (ROLE_SYSTEM.equals(role)) {
				AString content = RT.ensureString(RT.getIn(entry, K_CONTENT));
				if (started) {
					if (pendingLate.length() > 0) pendingLate.append("\n\n");
					pendingLate.append(covia.adapter.agent.Labels.wrapSystem(
						dialect, content != null ? content.toString() : ""));
					pendingLateIndices.add(Math.toIntExact(i));
				} else if (none) {
					if (leading.length() > 0) leading.append("\n\n");
					if (content != null) leading.append(content);
					leadingIndices.add(Math.toIntExact(i));
				} else {
					providerIndex[Math.toIntExact(i)] = out.count();
					out = out.conj(entry);
				}
				continue;
			}
			if (pendingLate.length() > 0) {
				ACell content = RT.getIn(entry, K_CONTENT);
				if (ROLE_USER.equals(role) && content instanceof AString text) {
					entry = ((AMap<AString, ACell>) entry).assoc(K_CONTENT,
						Strings.create(pendingLate + "\n\n" + text));
					mapTo(pendingLateIndices, providerIndex, out.count());
				} else {
					long syntheticIndex = out.count();
					out = out.conj(Maps.of(K_ROLE, ROLE_USER, K_CONTENT,
						Strings.create(pendingLate.toString())));
					mapTo(pendingLateIndices, providerIndex, syntheticIndex);
				}
				pendingLate.setLength(0);
				pendingLateIndices.clear();
			}
			if (!started) {
				started = true;
				if (none && leading.length() > 0) {
					// Fold the head into the first user message; any other first
					// message gets it as its own user turn immediately before.
					ACell content = RT.getIn(entry, K_CONTENT);
					if (ROLE_USER.equals(role) && content instanceof AString text) {
						entry = ((AMap<AString, ACell>) entry).assoc(K_CONTENT,
							Strings.create(leading + "\n\n" + text));
						mapTo(leadingIndices, providerIndex, out.count());
					} else {
						long syntheticIndex = out.count();
						out = out.conj(Maps.of(K_ROLE, ROLE_USER, K_CONTENT, Strings.create(leading.toString())));
						mapTo(leadingIndices, providerIndex, syntheticIndex);
					}
				}
			}
			providerIndex[Math.toIntExact(i)] = out.count();
			out = out.conj(entry);
		}
		if (pendingLate.length() > 0) {
			long syntheticIndex = out.count();
			out = out.conj(Maps.of(K_ROLE, ROLE_USER, K_CONTENT,
				Strings.create(pendingLate.toString())));
			mapTo(pendingLateIndices, providerIndex, syntheticIndex);
		}
		if (none && !started && leading.length() > 0) {
			long syntheticIndex = out.count();
			out = out.conj(Maps.of(K_ROLE, ROLE_USER, K_CONTENT, Strings.create(leading.toString())));
			mapTo(leadingIndices, providerIndex, syntheticIndex);
		}
		Set<Long> translated = new java.util.HashSet<>();
		for (Long mark : cacheMarks) {
			if (mark == null || mark < 0 || mark >= providerIndex.length) continue;
			long mapped = providerIndex[mark.intValue()];
			if (mapped >= 0) translated.add(mapped);
		}
		return new NormalisedMessages(out, Set.copyOf(translated));
	}

	private static void mapTo(java.util.List<Integer> canonicalIndices,
			long[] providerIndices, long providerIndex) {
		for (int canonicalIndex : canonicalIndices) providerIndices[canonicalIndex] = providerIndex;
	}

	/**
	 * Converts a user message's content-block array to LangChain4j contents
	 * (vision support, covia#198). Recognised blocks:
	 * <ul>
	 *   <li>{@code {type: "text", text: "…"}}</li>
	 *   <li>{@code {type: "image", source: {type: "base64", mediaType: "image/jpeg",
	 *       data: "…"}}}</li>
	 * </ul>
	 * Unknown block or source types fail loudly — a silently-dropped image is a
	 * wrong answer, not a degraded one.
	 */
	static List<Content> toUserContents(AVector<ACell> blocks) {
		List<Content> contents = new ArrayList<>();
		for (long i = 0; i < blocks.count(); i++) {
			ACell block = blocks.get(i);
			AString type = RT.ensureString(RT.getIn(block, "type"));
			String t = (type != null) ? type.toString() : null;
			if ("text".equals(t)) {
				AString text = RT.ensureString(RT.getIn(block, "text"));
				if (text == null) throw new InvalidInputException(
					"content[" + i + "]: text block requires a 'text' string");
				contents.add(TextContent.from(text.toString()));
			} else if ("image".equals(t)) {
				AString srcType = RT.ensureString(RT.getIn(block, "source", "type"));
				if (!"base64".equals(srcType != null ? srcType.toString() : null)) {
					throw new InvalidInputException(
						"content[" + i + "]: image source.type must be \"base64\" (got "
						+ srcType + ")");
				}
				AString mediaType = RT.ensureString(RT.getIn(block, "source", "mediaType"));
				AString data = RT.ensureString(RT.getIn(block, "source", "data"));
				if (mediaType == null || data == null) {
					throw new InvalidInputException(
						"content[" + i + "]: image source requires 'mediaType' and 'data' (base64)");
				}
				contents.add(ImageContent.from(data.toString(), mediaType.toString()));
			} else {
				throw new InvalidInputException(
					"content[" + i + "]: unknown block type '" + t
					+ "' — supported: text, image");
			}
		}
		if (contents.isEmpty()) throw new InvalidInputException(
			"user content array must contain at least one block");
		return contents;
	}

	/**
	 * Replaces {@code {type: "image", source: {type: "asset", ref: "…"}}} blocks
	 * with inline base64 blocks by resolving the reference and reading the
	 * content — under the <b>caller's</b> authority. This is the preferred way
	 * to pass images: the venue persists operation input in the job record, so
	 * an inline base64 image would land (multi-MB, possibly sensitive) in
	 * durable lattice history, while a content reference keeps the record tiny.
	 * Asset references remain content-address deduped. The ref accepts any
	 * resolvable content form — an
	 * asset hash ({@code a/<hash>}), a workspace path ({@code w/…}) holding
	 * either asset metadata or a reference string, a file/DLFS path, or a DID URL.
	 * Messages without asset image blocks pass through unchanged.
	 */
	@SuppressWarnings("unchecked")
	AVector<ACell> resolveImageRefs(AVector<ACell> messages, RequestContext ctx) {
		AVector<ACell> out = messages;
		for (long i = 0; i < messages.count(); i++) {
			ACell entry = messages.get(i);
			AString role = RT.ensureString(RT.getIn(entry, K_ROLE));
			if (role == null || !"user".equals(role.toString())) continue;
			ACell contentCell = RT.getIn(entry, K_CONTENT);
			if (!(contentCell instanceof AVector)) continue;
			AVector<ACell> blocks = (AVector<ACell>) contentCell;
			AVector<ACell> newBlocks = blocks;
			for (long j = 0; j < blocks.count(); j++) {
				ACell block = blocks.get(j);
				AString type = RT.ensureString(RT.getIn(block, "type"));
				AString srcType = RT.ensureString(RT.getIn(block, "source", "type"));
				if (type == null || !"image".equals(type.toString())) continue;
				if (srcType == null || !"asset".equals(srcType.toString())) continue;
				newBlocks = newBlocks.assoc(j, resolveImageAsset(block, ctx));
			}
			if (newBlocks != blocks) {
				AMap<AString, ACell> newEntry = ((AMap<AString, ACell>) entry).assoc(K_CONTENT, newBlocks);
				out = out.assoc(i, newEntry);
			}
		}
		return out;
	}

	/** An image in the request that cannot be read: the ref and why. */
	public static final String IMAGE_UNREADABLE = "image ref '%s' could not be read: %s";

	/** Resolves one referenced-image block to an inline base64 block. Fail-loud: an
	 *  unresolvable image is a wrong answer, not a degraded one. An image that
	 *  cannot be read is this request's failure, never the provider's, so it is
	 *  {@code InvalidInputException} even when its store is unavailable. */
	private ACell resolveImageAsset(ACell block, RequestContext ctx) {
		AString ref = RT.ensureString(RT.getIn(block, "source", "ref"));
		if (ref == null) throw new InvalidInputException(
			"image asset source requires a content 'ref' (asset, workspace, file, DLFS, or DID URL)");
		covia.venue.storage.ContentProvider.Resolved resolved;
		byte[] bytes;
		try {
			// Unified reference-addressed content resolution (Engine.resolveContent):
			// CAS assets, lattice values, and DLFS drive paths — every storage
			// mechanism, under the caller's authority.
			resolved = engine.resolveContent(ref, ctx);
			bytes = (resolved != null) ? resolved.content().getBlob().getBytes() : null;
		} catch (UnavailableException | java.io.IOException e) {
			throw new InvalidInputException(IMAGE_UNREADABLE.formatted(ref, describeFailure(e)), e);
		}
		String mime = (resolved != null) ? resolved.contentType() : null;
		if (bytes == null || bytes.length == 0) {
			throw new NotFoundException(
				"image ref '" + ref + "' did not resolve to content", ref.toString());
		}

		// Explicit mediaType on the block wins; else asset contentType; else sniff.
		AString mtOverride = RT.ensureString(RT.getIn(block, "source", "mediaType"));
		if (mtOverride != null) mime = mtOverride.toString();
		if (mime == null) mime = covia.utils.MimeUtils.guess(ref.toString(), bytes);
		if (mime == null || !mime.startsWith("image/")) {
			throw new InvalidInputException(
				"image ref '" + ref + "' has no image media type (got " + mime
				+ ") — set source.mediaType explicitly");
		}

		String b64 = java.util.Base64.getEncoder().encodeToString(bytes);
		return Maps.of(
			K_TYPE, V_IMAGE,
			K_SOURCE, Maps.of(
				K_TYPE, V_BASE64,
				K_MEDIA_TYPE, Strings.create(mime),
				K_DATA, Strings.create(b64)));
	}


	/**
	 * Converts Convex message maps to LangChain4j ChatMessage list.
	 * Supports all message types: system, user, assistant (with toolCalls), tool.
	 */
	@SuppressWarnings("unchecked")
	static List<ChatMessage> toChatMessages(AVector<ACell> messages) {
		return toChatMessages(messages, Set.of());
	}

	/** The langchain4j message attribute the Anthropic mapper turns into {@code cache_control}. */
	static final java.util.Map<String, Object> CACHE_ATTRIBUTE = java.util.Map.of("cache_control", "ephemeral");

	/**
	 * Converts the canonical {@code {role, content, ...}} messages to LangChain4j
	 * messages. A message whose index is in {@code cacheMarks} carries the
	 * cache attribute: the Anthropic mapper places {@code cache_control} on its
	 * last content block, making it a prompt-cache breakpoint (other providers
	 * ignore the attribute).
	 */
	@SuppressWarnings("unchecked")
	static List<ChatMessage> toChatMessages(AVector<ACell> messages, Set<Long> cacheMarks) {
		return toChatMessages(messages, cacheMarks, null, null);
	}

	/** Provider-aware form. Optional {@code providerState} is restored only
	 * when its recorded provider and model exactly match this invocation. */
	@SuppressWarnings("unchecked")
	static List<ChatMessage> toChatMessages(AVector<ACell> messages, Set<Long> cacheMarks,
			String provider, String modelName) {
		List<ChatMessage> result = new ArrayList<>();
		for (long i = 0; i < messages.count(); i++) {
			ACell entry = messages.get(i);
			AString role = RT.ensureString(RT.getIn(entry, K_ROLE));
			if (role == null) continue;
			boolean marked = cacheMarks.contains(i);

			String roleStr = role.toString();
			switch (roleStr) {
				case "system": {
					AString content = RT.ensureString(RT.getIn(entry, K_CONTENT));
					if (content != null) result.add(SystemMessage.from(content.toString()));
					break;
				}
				case "user": {
					ACell contentCell = RT.getIn(entry, K_CONTENT);
					UserMessage user;
					if (contentCell instanceof AVector) {
						// Multimodal content blocks (vision, covia#198):
						// [{type:"text", text:"…"}, {type:"image",
						//   source:{type:"base64", mediaType:"image/jpeg", data:"…"}}]
						user = UserMessage.from(toUserContents((AVector<ACell>) contentCell));
					} else if (contentCell != null) {
						// Agent requests are commonly structured objects. Preserve that
						// information as readable JSON just like the assembler's persisted
						// history renderer; dropping the turn leaves Anthropic with a
						// system-only request, which its Messages API rejects.
						AString content = RT.ensureString(contentCell);
						String text = (content != null)
							? content.toString() : JSON.print(contentCell).toString();
						user = UserMessage.from(text);
					} else {
						break;
					}
					result.add(marked ? user.toBuilder().attributes(CACHE_ATTRIBUTE).build() : user);
					break;
				}
				case "assistant": {
					AString content = RT.ensureString(RT.getIn(entry, K_CONTENT));
					ACell tcCell = RT.getIn(entry, K_TOOL_CALLS);
					AiMessage ai;
					if (tcCell instanceof AVector && ((AVector<ACell>) tcCell).count() > 0) {
						List<ToolExecutionRequest> reqs = new ArrayList<>();
						AVector<ACell> toolCalls = (AVector<ACell>) tcCell;
						for (long j = 0; j < toolCalls.count(); j++) {
							ACell tc = toolCalls.get(j);
							AString name = RT.ensureString(RT.getIn(tc, K_NAME));
							ACell args = RT.getIn(tc, K_ARGUMENTS);
							AString id = RT.ensureString(RT.getIn(tc, K_ID));
							if (name != null) {
								// Synthetic ID if LLM didn't provide one (e.g. Ollama)
								String idStr = ToolCallIds.normalise(
									(id != null) ? id : name).toString();
								reqs.add(ToolExecutionRequest.builder()
									.id(idStr)
									.name(name.toString())
									.arguments(ToolCallArguments.toProviderJson(args))
									.build());
							}
						}
						String text = (content != null) ? content.toString() : null;
						ai = new AiMessage(text, reqs);
					} else if (content != null && !content.toString().isBlank()) {
						ai = AiMessage.from(content.toString());
					} else {
						// A signed continuation can have neither visible text nor tools.
						ai = ProviderState.restore(provider, modelName,
							RT.getIn(entry, Fields.PROVIDER_STATE), AiMessage.builder().build());
						if (ai.thinking() == null && ai.attributes().isEmpty()) break;
					}
					ai = ProviderState.restore(provider, modelName,
						RT.getIn(entry, Fields.PROVIDER_STATE), ai);
					if (marked) {
						Map<String, Object> attributes = new LinkedHashMap<>(ai.attributes());
						attributes.putAll(CACHE_ATTRIBUTE);
						ai = ai.toBuilder().attributes(attributes).build();
					}
					result.add(ai);
					break;
				}
				case "tool": {
					AString id = RT.ensureString(RT.getIn(entry, K_ID));
					AString name = RT.ensureString(RT.getIn(entry, K_NAME));
					AString content = RT.ensureString(RT.getIn(entry, K_CONTENT));
					if (name != null && content != null) {
						String idStr = ToolCallIds.normalise(
							(id != null) ? id : name).toString();
						var builder = ToolExecutionResultMessage.builder()
							.id(idStr)
							.toolName(name.toString())
							.text(content.toString());
						ACell rawIsError = RT.getIn(entry, K_IS_ERROR);
						if (rawIsError instanceof CVMBool) {
							builder.isError(CVMBool.TRUE.equals(rawIsError));
						}
						if (marked) builder.attributes(CACHE_ATTRIBUTE);
						result.add(builder.build());
					}
					break;
				}
			}
		}
		return result;
	}

	/**
	 * Converts Convex tool definition maps to LangChain4j ToolSpecification list.
	 *
	 * <p>Tool format: {@code {name, description, parameters?}}. Parameters follow
	 * JSON Schema: {@code {type: "object", properties: {p: {type, description}}, required: [...]}}.</p>
	 */
	static List<ToolSpecification> toToolSpecifications(AVector<ACell> tools) {
		List<ToolSpecification> specs = new ArrayList<>();
		for (long i = 0; i < tools.count(); i++) {
			ACell tool = tools.get(i);
			AString name = RT.ensureString(RT.getIn(tool, K_NAME));
			if (name == null) continue;
			AString desc = RT.ensureString(RT.getIn(tool, Strings.intern("description")));

			ToolSpecification.Builder builder = ToolSpecification.builder()
				.name(name.toString());
			if (desc != null) builder.description(desc.toString());

			ACell params = RT.getIn(tool, K_PARAMETERS);
			if (params instanceof AMap) {
				@SuppressWarnings("unchecked")
				JsonObjectSchema schema = toJsonObjectSchema((AMap<AString, ACell>) params);
				if (schema != null) builder.parameters(schema);
			}

			specs.add(builder.build());
		}
		return specs;
	}

	// ========== Response format conversion ==========

	/**
	 * Converts a Convex response format specification to a LangChain4j ResponseFormat.
	 *
	 * <p>Accepts three forms:</p>
	 * <ul>
	 *   <li>{@code null} → returns null (no format constraint, default text)</li>
	 *   <li>{@code "text"} → returns null (explicit text, same as default)</li>
	 *   <li>{@code "json"} → {@link ResponseFormat#JSON} (JSON mode, no schema)</li>
	 *   <li>Map {@code {name: "...", schema: {type: "object", ...}}} →
	 *       strict JSON schema mode with {@link JsonSchema}</li>
	 * </ul>
	 */
	@SuppressWarnings("unchecked")
	static ResponseFormat toResponseFormat(ACell cell) {
		if (cell == null) return null;

		// String shorthand: "json" or "text"
		AString str = RT.ensureString(cell);
		if (str != null) {
			if ("json".equals(str.toString())) return ResponseFormat.JSON;
			// "text" or anything else → default (no constraint)
			return null;
		}

		// Map form: {name: "...", schema: {type: "object", properties: {...}}}
		if (cell instanceof AMap) {
			AMap<AString, ACell> map = (AMap<AString, ACell>) cell;
			AString name = RT.ensureString(map.get(K_NAME));
			ACell schemaCell = map.get(K_SCHEMA);

			if (schemaCell instanceof AMap) {
				AMap<AString, ACell> schemaMap = (AMap<AString, ACell>) schemaCell;
				JsonObjectSchema rootElement = toJsonObjectSchema(schemaMap);
				if (rootElement != null) {
					JsonSchema jsonSchema = JsonSchema.builder()
						.name((name != null) ? name.toString() : "response")
						.rootElement(rootElement)
						.build();
					return ResponseFormat.builder()
						.type(ResponseFormatType.JSON)
						.jsonSchema(jsonSchema)
						.build();
				}
			}

			// Map without valid schema → JSON mode (no strict schema)
			return ResponseFormat.JSON;
		}

		return null;
	}

	// ========== JSON Schema conversion ==========

	/** Keywords the typed schema elements have no place for, in the order a description gives them. */
	private static final List<AString> CONSTRAINTS = List.of(
		Strings.intern("const"), Strings.intern("default"), Strings.intern("minimum"), Strings.intern("maximum"),
		Strings.intern("exclusiveMinimum"), Strings.intern("exclusiveMaximum"), Strings.intern("multipleOf"),
		Strings.intern("minLength"), Strings.intern("maxLength"), Strings.intern("pattern"), Strings.intern("format"),
		Strings.intern("minItems"), Strings.intern("maxItems"), Strings.intern("uniqueItems"),
		Strings.intern("minProperties"), Strings.intern("maxProperties"), Strings.intern("examples"));

	/** Comes before the keywords, as JSON, that a description carries. */
	static final String CONSTRAINED = "Constraints: ";

	private static final AString K_ADDITIONAL_PROPERTIES = Strings.intern("additionalProperties");

	/**
	 * What a model is told of {@code schema} in words: its description, then as
	 * JSON the keywords that the typed schema elements cannot hold. They go in
	 * the description, which every provider takes, since some refuse a whole
	 * request for a keyword they do not support.
	 *
	 * @return the description, or null when there is nothing to say
	 */
	private static String described(AMap<AString, ACell> schema) {
		AString description = RT.ensureString(schema.get(K_DESCRIPTION));
		AMap<AString, ACell> constraints = Maps.empty();
		if (schema.get(K_ENUM) instanceof AVector<?> values && !allStrings(values)) constraints = constraints.assoc(K_ENUM, values);
		for (AString keyword : CONSTRAINTS) {
			if (schema.containsKey(keyword)) constraints = constraints.assoc(keyword, schema.get(keyword));
		}
		// The schema of a map's values. Whether other properties are allowed at all needs no telling.
		if (schema.get(K_ADDITIONAL_PROPERTIES) instanceof AMap<?, ?> values && !values.isEmpty()) {
			constraints = constraints.assoc(K_ADDITIONAL_PROPERTIES, values);
		}
		if (constraints.isEmpty()) return (description == null) ? null : description.toString();
		String told = CONSTRAINED + JSON.toString(constraints);
		return (description == null || description.isEmpty()) ? told : description + " " + told;
	}

	private static boolean allStrings(AVector<?> values) {
		for (ACell value : values) if (!(value instanceof AString)) return false;
		return true;
	}

	/**
	 * Converts a Convex map representing a JSON Schema object to a JsonObjectSchema.
	 */
	@SuppressWarnings("unchecked")
	static JsonObjectSchema toJsonObjectSchema(AMap<AString, ACell> schema) {
		ACell propsCell = schema.get(Strings.intern("properties"));
		if (!(propsCell instanceof AMap)) return null;

		AMap<AString, ACell> properties = (AMap<AString, ACell>) propsCell;
		JsonObjectSchema.Builder builder = JsonObjectSchema.builder();

		properties.forEach((key, value) -> {
			if (key != null && value instanceof AMap) {
				JsonSchemaElement element = toSchemaElement((AMap<AString, ACell>) value);
				if (element != null) {
					builder.addProperty(key.toString(), element);
				}
			}
		});

		ACell reqCell = schema.get(Strings.intern("required"));
		if (reqCell instanceof AVector) {
			AVector<ACell> required = (AVector<ACell>) reqCell;
			List<String> reqList = new ArrayList<>();
			for (long i = 0; i < required.count(); i++) {
				AString r = RT.ensureString(required.get(i));
				if (r != null) reqList.add(r.toString());
			}
			if (!reqList.isEmpty()) builder.required(reqList);
		}

		String description = described(schema);
		if (description != null) builder.description(description);

		return builder.build();
	}

	/**
	 * Converts a single JSON Schema property map to a JsonSchemaElement.
	 *
	 * <p>Supports: string, number, integer, boolean, array (with items), object (nested),
	 * enum (string type with {@code enum} array), and unchanged union or
	 * unconstrained schemas through the upstream raw schema representation.
	 * Limits, defaults and other keywords the typed elements cannot hold are
	 * told in the description ({@link #described}).</p>
	 */
	@SuppressWarnings("unchecked")
	static JsonSchemaElement toSchemaElement(AMap<AString, ACell> prop) {
		AString type = RT.ensureString(prop.get(K_TYPE));

		// Keep unions and unconstrained values in their declared form. In
		// particular, MCP token caps accept an array or "unrestricted", never
		// an object. The upstream raw schema also preserves scalar/array input
		// for tools whose parameter accepts any JSON value.
		if (type == null || prop.containsKey(K_ONE_OF) || prop.containsKey(K_ANY_OF)) {
			return JsonRawSchema.from(JSON.toString(prop));
		}
		String descStr = described(prop);

		// Check for enum values — applies to string type
		ACell enumCell = prop.get(K_ENUM);
		if (enumCell instanceof AVector) {
			AVector<ACell> enumVec = (AVector<ACell>) enumCell;
			List<String> enumValues = new ArrayList<>();
			for (long i = 0; i < enumVec.count(); i++) {
				AString val = RT.ensureString(enumVec.get(i));
				if (val != null) enumValues.add(val.toString());
			}
			if (!enumValues.isEmpty()) {
				return JsonEnumSchema.builder()
					.description(descStr)
					.enumValues(enumValues)
					.build();
			}
		}

		String typeStr = type.toString();
		switch (typeStr) {
			case "string":
				return JsonStringSchema.builder().description(descStr).build();
			case "number":
				return JsonNumberSchema.builder().description(descStr).build();
			case "integer":
				return JsonIntegerSchema.builder().description(descStr).build();
			case "boolean":
				return JsonBooleanSchema.builder().description(descStr).build();
			case "array": {
				JsonArraySchema.Builder builder = JsonArraySchema.builder().description(descStr);
				ACell itemsCell = prop.get(K_ITEMS);
				if (itemsCell instanceof AMap) {
					JsonSchemaElement itemSchema = toSchemaElement((AMap<AString, ACell>) itemsCell);
					if (itemSchema != null) builder.items(itemSchema);
				}
				return builder.build();
			}
			case "object": {
				JsonObjectSchema obj = toJsonObjectSchema(prop);
				if (obj != null) return obj;
				// Object with no sub-properties — return empty schema (required for Gemini compat)
				JsonObjectSchema.Builder b = JsonObjectSchema.builder();
				if (descStr != null) b.description(descStr);
				return b.build();
			}
			default:
				return JsonStringSchema.builder().description(descStr).build();
		}
	}
}
