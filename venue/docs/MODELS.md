# Models — model definition assets

**Status:** implemented (v1). Built-in LangChain models are generated from a
single data manifest, published as complete operation assets under `v/models/`,
and discovered from that catalog. Provider-operation paths remain compatible.

See [OPERATIONS.md](./OPERATIONS.md) for operations, argument defaults and the
`/v/` namespace, [AGENT_CONTEXT.md](./AGENT_CONTEXT.md) for how a model's
declarations shape a prompt, [AGENT_TEMPLATES.md](./AGENT_TEMPLATES.md) for
agent configuration, and [SKILLS.md](./SKILLS.md) for the asset pattern this
mirrors.

---

## 1. Problem

Before this change, an agent named its model twice, in two vocabularies: `llmOperation` was a
lattice path to a *provider* operation (`v/ops/langchain/anthropic`), and
`model` is that provider's bare id (`claude-sonnet-5-6`). Everything the venue
knows about a particular model lives wherever it happened to be put:

- assembly facts — context budget, tool calling, label dialect, how late tool
  results are shown — on the provider operation's `model` facet, per model
  under `byModel`;
- the model lists, default model and recommendations that `llm:models`
  reported — in Java (`LangChainAdapter.HOSTED_PROVIDERS`);
- default inputs for a model — `maxTokens`, a `url`, a deployment's key —
  nowhere: an operator hand-writes a config layer per provider
  (AGENT_TEMPLATES.md shows `w/agent-config/providers/anthropic`);
- per-deployment variants (Azure OpenAI, a proxy, a fine-tune) — the same
  hand-written layer, again.

There is no catalog of models to list, reference, pin or share, and the facts
about one model are split across an asset, a map inside it, a Java table and
a user's workspace.

## 2. Principles

1. **A model is an operation.** The thing an agent calls is "run inference
   with model X through provider Y"; that is an operation, and Covia already
   has operation assets with argument defaults. A model definition is the
   provider operation preset for one model — not a new kind of thing. Its
   defaults shape the call; they do not restrict it.
2. **Declared as data, on the asset.** What the venue knows about a model is
   on the model asset, readable with the accessors that already read the
   `model` facet. No model facts in Java.
3. **One authored fact, one home.** The provider operation is the authoring
   source for its API contract, endpoint and secret convention; the model
   asset is the source for the model's nature; an agent states only what is
   true of its use. A model asset materialises the provider operation contract
   as a generated snapshot so it remains a complete, safe operation asset;
   those copied fields are derived, never independently authored.
4. **The id is data; the path is a name.** `model.id` and
   `operation.default.model` carry the provider's id verbatim —
   `gpt-5.6-terra`, `qwen2.5:7b`, `google/gemini-3.6-flash`. The catalog uses
   that id directly where the path grammar permits and exposes the exact id in
   every listing. An alias need not equal the id, and no consumer parses a
   path to discover it.
5. **Identity is the hash of the preset.** A model asset is content-addressed.
   Catalog paths, aliases and pins are names for hashes; `a/<hash>` identifies
   the immutable operation metadata and defaults. It does not claim that a
   caller cannot override those defaults, nor pin provider code, credentials,
   endpoint behaviour or upstream model weights.
6. **Policy stays in capabilities.** Defaults are purpose-shaping, never
   policy. A caller may override `model`, `url`, `apiKey` or any other default.
   If a deployment must constrain an argument, a capability gate evaluates
   the effective input at dispatch (OPERATIONS.md, *Argument defaults*).

## 3. A model is an operation asset

```json
{
  "name": "Claude Sonnet 5.6",
  "description": "Anthropic's balanced model: tool calling, prompt caching, 1M context.",
  "creator": "Covia",
  "operation": {
    "adapter": "langchain:anthropic",
    "secretFields": ["apiKey"],
    "secretKey": "ANTHROPIC_API_KEY",
    "default": { "model": "claude-sonnet-5-6", "maxTokens": 16000 },
    "input":   { "type": "object", "properties": { "...": "the provider's input schema" } },
    "output":  { "type": "object", "properties": { "...": "the provider's output schema" } }
  },
  "model": {
    "id": "claude-sonnet-5-6",
    "provider": "v/ops/langchain/anthropic",
    "options":  { "toolCalling": true },
    "budget":   { "bytes": 800000 },
    "tags":     ["balanced"]
  }
}
```

| Field | Meaning |
|-------|---------|
| `operation` contract | A generated snapshot of every provider-operation field needed for correct dispatch, validation, discovery and persistence: at least `adapter`, `input`, `output`, `secretKey`, `secretFields`, `strict`, plus any execution-relevant top-level protocol annotations the provider declares. A model asset adds no adapter code, but it must not lose behaviour or redaction by copying only the input schema. |
| `operation.default` | The preset: the provider's model id under `model`, plus model-specific defaults such as `maxTokens` or `temperature`. Deployment fields originate on the serving operation — for example `operation.default.url` and `operation.secretKey` — and enter the generated snapshot from there. Defaults merge under the caller's input at dispatch; the caller always wins. An `apiKey` default may only be an `s/<SECRET>` reference, never credential material. |
| `model.id` | The exact, case-sensitive provider model id. This is authoritative for discovery; paths are never parsed to recover it. For a normal catalog entry it equals `operation.default.model`. |
| `model.provider` | The serving-profile operation from which the operation snapshot and provider-level facet were derived. The profile resolver follows it once (§5); it is provenance and inheritance for declared behaviour, not an execution-site reference. |
| `model.options`, `model.budget` | The model's assembly facts, in the facet's existing shape; only what differs from the provider's. |
| `model.tags` | Free vocabulary for discovery (`balanced`, `quality`, `economical`, `coding`, `local`…). |

A model asset is invocable directly — `grid:run v/models/anthropic/claude-sonnet-5-6 {messages: […]}` — because it is an operation. An agent uses it with the key it already has:

```json
{ "llmOperation": "v/models/anthropic/claude-sonnet-5-6" }
```

`config.model`, `url` and `apiKey` keep their meaning and still win over the
asset's defaults. The effective model profile follows the effective model id,
not blindly the asset's default (§5): overriding Sonnet with Opus must not keep
Sonnet's budget and capabilities. A fine-tune is normally published as its own
model asset, but using its id as a caller override remains valid. Restrictions
on either form belong in capabilities, not metadata.

A session may run on a model of its own: its settings
([AGENT_SESSIONS.md](./AGENT_SESSIONS.md)) may carry `llmOperation`, `model`,
`url`, `apiKey`, `modelOptions`, `modelProfile` and `providerOptions`, composed
over the agent's config as `agent:update` composes a change. A session that
names a different `llmOperation` does not inherit the agent's `model`, `url`,
`apiKey`, `providerOptions` or `modelProfile`, which were written for the
agent's operation; the agent's `modelOptions`, `maxTokens`, `temperature`,
`topP` and `cache` describe how it uses a model and still apply. Naming only a
`model` keeps the agent's operation and all of its config. The session's
cycles, queries, summaries and `agent:context` use the session's model, and
the agent's other sessions keep the agent's.

An agent that another agent controls, as one it created is, thinks with that
agent's authority and keys ([UCAN.md](./UCAN.md)). When neither its config nor
the session names an `llmOperation`, `url` or `apiKey`, it runs on its
controller's model: the same seven settings, read from the controller's config
at each cycle, with any the agent names itself (a `model`, say) in their place.
So it follows the controller when that agent's model changes. One that names a
model is put on its controller's by clearing it: `agent:update` with
`llmOperation: null`. Nothing is written
into its own config. A controller whose `apiKey` is written out rather than a
reference passes nothing on, and one that names no `llmOperation` has nothing
to; the venue's default then applies. The controller's caps must cover its key's
use and the provider's address, as for any model call made with its authority.

## 4. Paths

### 4.1 The catalog: `v/models/<provider>/<id-path>`

Venue-provided models live in a catalog region beside `v/ops/`, `v/skills/`
and `v/agents/templates/`, installed through the focused
`AAdapter.installModel` seam and materialised at boot:

```
v/models/anthropic/claude-sonnet-5-6
v/models/anthropic/claude-haiku-5-5
v/models/openai/gpt-5.6-terra
v/models/gemini/gemini-3.6-flash
v/models/ollama/qwen2.5:7b
v/models/openrouter/google/gemini-3.6-flash
v/models/openrouter/meta-llama/llama-4-maverick
v/models/azure-prod/gpt-5.4-mini
```

**`<provider>`** is a stable catalog key for a *serving profile*: the provider
operation referenced by the model assets below it. The built-ins use familiar
names — `anthropic`, `openai`, `gemini`, `ollama`, `openrouter`, `xai`,
`deepseek`, `mistral` — but the key is not derived from
`operation.adapter`. An operator may add `azure-prod`, `openai-proxy` or
`ollama-gpu` operations that dispatch through an existing adapter with their
own endpoint and secret convention. The catalog groups models by who serves
them, not who made them: Llama through Ollama and Llama through OpenRouter are
different entries, and two deployments of the same OpenAI model can coexist
under different serving profiles.

**`<id-path>`** is the readable catalog form of `model.id`. The id stored on
the asset is **verbatim and case-sensitive** — the string the provider's API
takes and `operation.default.model` carries. A listing always returns that
field, so a model or person can copy it into config without translating a
catalog path.

A `/` inside an id is a namespace boundary, which is exactly what an
aggregator means by it: `google/gemini-3.6-flash` under `openrouter` is the
`google` namespace holding `gemini-3.6-flash`. So the depth of the catalog
under `v/models/<provider>/` is the depth of that provider's ids —
`covia:list v/models/anthropic` lists models, `covia:list v/models/openrouter`
lists vendors and `covia:list v/models/openrouter/google` lists that vendor's
models. Installation walks the complete id and rejects a record/namespace
prefix collision — for example a provider cannot publish both `foo` and
`foo/bar` in the same serving profile. Discovery walks recursively; it never
assumes every provider is uniformly flat or namespaced.

**What constrains a path.** The `[a-z][a-z0-9-]*` rule that `v/ops/` names
follow is the existing install-time validator (`AAdapter.isValidCatalogPath`),
a convention chosen for operation names. `v/models/` needs its own validator:

- the serving-profile segment follows the ordinary catalog-name grammar;
- each id segment matches `[A-Za-z0-9][A-Za-z0-9._:+@-]*`;
- segments are non-empty and neither `.` nor `..`;
- a path has no leading or trailing `/`, backslash, percent escape, query,
  fragment, control character or non-canonical Unicode form;
- joining the id segments with `/` equals `model.id` for a canonical entry.

This v1 grammar covers the known hosted, OpenRouter and Ollama ids while
keeping lattice paths, DID URLs and HTTP references unambiguous. A provider id
outside it remains usable in an authored asset addressed through `/o/` or
`a/<hash>`, but is not installed in `v/models/` until Covia defines one
canonical reversible path encoding. Do not improvise an encoding at install
time.

### 4.2 Aliases

An alias is a second catalog entry for the same hash. `v/models/anthropic/claude-haiku`
declared against the asset that `v/models/anthropic/claude-haiku-4-5-20251001`
names is how "the current Haiku" is expressed; moving the alias is a
re-declaration. Every venue catalog name is operator-mutable, including a
dated-looking one; immutability comes only from `a/<hash>`. A venue may adopt
the convention that dated names never move, but the resolver does not enforce
that promise. There is no `latest` convention beyond this; an alias is an
ordinary name.

Generated models have one canonical binding whose id path reconstructs
`model.id`; aliases are additional bindings in the same serving profile.
`llm:models` groups bindings by asset hash, prefers that canonical `op` when it
is present, and lists the other names under `aliases`.

### 4.3 The adapter mirror

Every catalog region is mirrored under the installing adapter's own subtree
(OPERATIONS.md, `/v/adapters/<name>/`); the mirror for models follows the
existing rule without a new case:

```
v/adapters/langchain/models/<provider>/<id-path>
```

It is the same hash as the canonical entry — the lattice shares the value —
and is published and retracted with the adapter as one unit.

### 4.4 The user's side

| Location | Example | What it is |
|----------|---------|------------|
| Asset store | `a/<hash>` | The model-operation preset. Immutable, content-addressed and portable to venues with a compatible local adapter. |
| Venue catalog | `v/models/anthropic/claude-sonnet-5-6` | The venue's name for it, materialised at boot or declared by the operator. |
| User operations | `o/sonnet` | The user's own name for a model operation — a pin of a venue or remote asset, or an authored definition (a private deployment referring to its own secret, never embedding the credential). `/o/` is the existing user operations registry: typed, validated, pinned to `/a/` on invoke (GRID_LATTICE_DESIGN.md §4.3). |
| Workspace draft | `w/drafts/my-model` | A definition being iterated with `covia:write`; invocable as any workspace draft operation is. |
| Remote definition | `did:web:venue.example/v/models/anthropic/claude-sonnet-5-6` | Another venue's named model definition. Resolution fetches and hash-verifies the definition, then invocation executes locally with local adapters, secrets and context. To run inference on the publishing venue, use explicit `grid:run` with its `venue`. |

A model definition a user authors is an *operation* they own, so it lives in
`/o/` like every other operation they own — not in a `w/models/` region of its
own, which would be a second registry for the same kind of thing.

### 4.5 Pointers, not copies

Facts that are *about the serving profile* and *point at* models live on its
operation facet as references into the catalog:

```json
"model": {
  "options": { "systemMessages": "single", "requiresUserMessage": true, "cachePrefix": true },
  "budget":  { "bytes": 400000 },
  "default": "v/models/anthropic/claude-sonnet-5-6",
  "recommended": {
    "balanced":    "v/models/anthropic/claude-sonnet-5-6",
    "quality":     "v/models/anthropic/claude-opus-5-6",
    "longRunning": "v/models/anthropic/claude-fable-5-2",
    "economical":  "v/models/anthropic/claude-haiku-5-5"
  }
}
```

The serving operation is also the authoring home for deployment facts such as
its `operation.secretKey` and default `url`. Model generation copies the
effective operation contract into each model asset so invocation, validation
and redaction remain self-contained. Changing that provider contract produces
new model-asset hashes on the next publication; existing hashes remain the old
snapshots.

The venue's default LLM operation (`defaultLlmOperation` in venue config) is
now `v/models/anthropic/claude-sonnet-5-6`, with no change to the key or its
type: it was always an operation path.

### 4.6 What is never a path

`config.model` stays the provider's id and never becomes a reference. The
reference an agent holds is unambiguously `llmOperation`; `model` is an input
value that overrides one default. Catalog aliases and encoded paths therefore
never leak into provider API calls.

## 5. Resolution

### 5.1 The facet chain

Today the chain is *provider facet → `byModel` → `config.modelProfile`*. A
model asset makes the selected operation and its default model independently
addressable, but the caller may override that model. Resolution therefore
starts with the **effective input**, after `operation.default` has been merged
under the caller's arguments.

One engine-aware resolver returns the resolved model operation, serving
operation, effective model id, provider profile and assembly profile. When the
selected operation has no `model.provider` (the legacy provider-operation
form), that selected operation is itself the serving operation. The resolver
is used by agent assembly and inspection, discovery and the LangChain provider
edge; those paths do not reconstruct different answers. Its profile chain is:

> **provider facet** (reached through `model.provider`, followed once)
> **→ provider `byFamily` entry whose key the effective model id starts with**
> **→ provider `byModel[effectiveModelId]` compatibility entry**
> **→ model asset facet, only when `effectiveModelId == model.id`**
> **→ `config.modelProfile`**

Each layer is merged one key deep and states only what it changes. The
`byModel` hop retains compatibility for provider-operation calls and during
migration; model-specific facts should move to model assets. The conditional
model-asset hop is essential: invoking the Sonnet preset with an Opus override
must not retain Sonnet's budget, labels or tool capability. If neither the
provider nor another asset describes the override, provider-level facts apply
and the caller may supply `config.modelProfile`.

The execution profile stops after the conditional model-asset layer;
`config.modelProfile` is added only to the assembly profile and cannot change
the provider API dialect. `LangChainAdapter`'s system-message normalisation
reads the execution profile from the same resolved record. Generated model
assets keep provider-owned options such as `systemMessages` on the serving
operation; authored assets should follow the same convention:

| Fact | Home |
|------|------|
| `systemMessages`, `requiresUserMessage`, `cachePrefix`, `toolCallingByModel`, endpoint and secret convention | serving operation |
| `budget.bytes`, `toolCalling`, `labels`, tags and model-specific default inputs | model asset |
| this agent's assembly overrides (`options`, `budget`) | `config.modelProfile` |

`Models.resolve` follows `model.provider` through a lookup its caller
supplies: a cycle resolves each reference through the engine under its own
context. The static `modelProfile(meta, modelId, config)` does not follow it.

### 5.2 Defaults at dispatch

`operation.default` is applied where every operation's defaults are applied
— `JobManager` at dispatch — so the preset is not agent machinery: a direct
`grid:run`, an MCP tool call and an operation fetched from another venue all
get the same merge. The effective-model resolver reads the same declared
default for assembly and inspection, so `agent:context` exposes the model that
dispatch supplies later.

Caller values always win. Capability gates run after defaults and therefore
see the one effective input. A restriction on model ids, endpoints or secret
references can be expressed by a gate on a capability the call actually needs;
the invocation route and authority matter as described below. The
complete model operation snapshot carries `secretFields`, so an explicit
credential is redacted from durable Job state exactly as it is for the
provider operation.

Anthropic requires `max_tokens` on every wire request, but callers do not have
to repeat it. The built-in serving operation declares `maxTokens: 8192`; a
generated model may layer a model-specific value over that (the long-running
Fable preset uses 16000), and explicit call input wins over both. The adapter
requires the resulting effective value instead of accepting LangChain4j's
hidden 1024-token fallback. This remains a default, not a ceiling: deployments
that need an upper bound must enforce it at a boundary every relevant call
crosses, such as a required resource grant with a capability gate.

#### Policy boundaries

Model facets such as `toolCalling`, content support, `options` and `budget`
describe model behavior and context assembly. They confer no access rights.
Likewise, selecting a preset or setting `maxTokens` is not an enforced ceiling:
the call's input overrides defaults.

There is currently no dedicated `model/use` or `llm/invoke` action ability.
Generic lookup (`/run`, `/invoke`, `grid:run`) needs `invoke` on its supplied
reference. An `nb.gate` on that grant can inspect the effective `model`, `url`
and other arguments. Bound tools and configured framework calls do not need
this generic lookup permission, so an `invoke` gate does not constrain them.

Configured agent model calls are harness work under the controller's current
authority. `config.caps` narrows the agent's tool actions, not those model calls
([UCAN.md](UCAN.md) §5.4). Changing model configuration therefore relies on
the controller-authority check, not merely an `agent/write` grant.

Every HTTP model request requires `outbound/http/post` on the acting principal's
`outbound` resource, checked against the actual provider endpoint. This includes
inline API keys, providers needing no key and bound tools. Stored credentials
still require `secret/use`, and address policy still applies independently.
`admin/outbound/bypass` bypasses address policy only.

Model operations fail the job on every error (invalid input, unresolved model,
missing API key, key-grant or address-policy refusal, and provider failures),
never completing with a `{status: "FAILED"}` output value (#780).

An agent's configured model runs under harness authority; it adds no outbound
grant to the agent's caps. An ordinary bounded agent therefore cannot call its
own model as a tool unless explicitly granted that authority. Exact endpoint
grants can restrict destinations, and `nb.gate` on the required outbound grant
can inspect invocation arguments. Conditions on grants remain additive: another
unconditional covering grant can authorize the use. Model presets, `maxTokens`
and `invoke` grants alone are not operator-wide model allowlists or spend
ceilings. See [OUTBOUND.md](OUTBOUND.md) for enforcement and migration.

### 5.3 Inference options and upstream support

`model.options` supplies inference defaults. A call's `modelOptions` overrides
individual keys; agents forward `config.modelOptions` to each level-3 call.
These are distinct from `config.modelProfile`, which controls context assembly.
Catalog options are also published under the serving provider's `byModel`, so
provider-plus-id calls and model overrides select the same defaults as presets.

#### Settings every provider shares

A setting that several providers have goes by one Covia name, and each
provider's class sends it in that provider's terms. `providerOptions` is for
what one provider alone has.

| Setting | Sent as |
|---------|---------|
| `maxTokens` | `max_tokens`; `max_completion_tokens` to OpenAI and xAI, which have deprecated the other; `num_predict` to Ollama; `max_output_tokens` on the Responses API (§5.5) |
| `temperature`, `topP` | The provider's `temperature` and `top_p` |

An `openai` call whose `url` names another endpoint sends `max_tokens`, which
more of them know, unless its model is one of OpenAI's reasoning models. A limit given
in `providerOptions` under any of these names a provider has is sent in place of
`maxTokens`. Most providers count a model's hidden reasoning towards the limit,
so a low one can end a reply before it has any text; the reply's
`finishReason` is then `length`. That matters most for a model that always
reasons, as Mistral Large 4 and the GLM models Mistral serves do: leave
`maxTokens` out, or allow for a few thousand tokens of reasoning beside the
answer. Less reasoning is asked for in the provider's own terms, for Mistral
`providerOptions: {"reasoning_effort": "low"}`.

A setting a provider cannot take is never dropped in silence, unless it is only
a hint about cost, such as `cache`. The rule is that whoever set it learns
why, as early as that can be known:

1. When an agent is configured. `agent:create`, `agent:update` and
   `agent:updateSession` run the checks a call makes and give the reason among
   their `warnings`. The change is still made, since the model may be changed next.
   A config that names no `llmOperation` is not checked.
2. When a call is made. It fails with the reason before a key is looked up or
   anything is sent. In an agent the work that made the call fails with it, and
   once the config is corrected the next goes ahead. A value that is wrong for
   every model, such as a negative `maxTokens`, also suspends the agent, which
   `agent:resume` starts again ([AGENT_LOOP.md §3.4](AGENT_LOOP.md)).
3. When only the provider can tell, its refusal fails the call.

What a provider cannot take is part of what Covia knows of that provider: no
Responses API for `anthropic` and `gemini`, and no `providerOptions` for
`ollama` on its own API. What a model refuses for some values is declared on its
`model` facet (`mayRefuse`; [OPERATIONS.md](OPERATIONS.md#the-model-facet)).
Claude models from 5 on refuse `temperature` and `topP` values other than the
default, and GPT-6 Astra and Sol from 6.1 on refuse the two outright, so both
are declared there, except for Claude Haiku 4.5. So is `temperature` for
Mistral 5 models, which are reported to take only 1.0.

A schema in `responseFormat`, or a tool's `parameters`, is sent with its
properties in the order `required` lists them, and the others after them.
Models write their answer in the schema's order, so a caller who wants the
reasoning before the verdict lists it first in `required`; the order written in
`properties` is not kept, as a map has none.

The options below other than `emptyResponse` are Anthropic's, and other
providers ignore them, except that `cacheTtl` also applies to Claude through
OpenRouter.

#### Options

The Anthropic adapter maps these options onto LangChain4j. LangChain4j
owns HTTP, request serialization and response message conversion.

| Option | Meaning | Current standard Claude defaults |
|--------|---------|---------------------------------|
| `nativeSystemMessages` | Keep late instructions as system messages after the incoming user/tool-result turn; false selects the portable text fallback | `true` |
| `cacheTtl` | TTL for system, tool and conversation cache breakpoints: `5m` or `1h` | `5m` |
| `automaticCaching` | Use the provider's moving conversation breakpoint instead of explicit `cacheMarks` | `false` |
| `thinkingPrefixMismatch` | `provider` leaves enforcement unchanged; `error` rejects changed prefixes; `drop` requests dropping invalid thinking | `drop` |
| `preserveThinking` | Lossless thinking preservation across completed turns | `false`; enabling requires upstream support |
| `inlineToolChanges` | Native tool-addition/removal content blocks | `false`; enabling requires upstream support |
| `compaction` | Provider compaction with signed-block replay | `false`; enabling requires upstream support |

Every provider also takes `emptyResponse`: how a response with no text and no
tool calls after a normal stop is read. `stop`, the default, is a silent reply;
`content_filter` fails the call as declined by the provider; `error` fails it
as no answer. A provider that signals its refusals only by saying nothing gets
`content_filter` on its serving operation's `model.options`, and a model asset
or an agent's `modelOptions` can override it. A refusal or content filter the
provider reports, and a provider `error`, fail the call whatever this option
says. So does Anthropic's `schema_enforcement_failed`, which Claude Opus 5.6 and
Sonnet 5.6 give when their output never matched the schema: what came of it is
discarded, and no tool call in it runs.

A call the provider declines fails with `errorCode: "model:declined"` and
`info: {provider, model, category}`, where `category` is the provider's
own name for the kind of decline (Anthropic gives one) and is absent when there
is none. Neither they nor the message carry the provider's free text. A model
operation that wraps another passes the failure on by failing with the exception
it received (`ModelDeclinedException`), whose code and info its own job then
records. In an agent's session the declined content is not sent again
([AGENT_CONTEXT.md §1.4](AGENT_CONTEXT.md#14-entries-a-model-provider-declined)).

Every call is streamed from its provider, and its result is the whole reply,
as if it had not been. With `stream: true` the operation publishes the reply as
its Job's `progress` while it is written, a few times a second at most:
`{message, data: {received, content?}}`, where `received` counts the bytes of
response so far and grows with anything the provider sends, keep-alives
included, and `content` is the text so far. Reasoning and tool calls are never
in it. An endpoint that answers with an ordinary JSON document is read as such.

A relay may advertise `Covia-Relay-Probe: v1` on a `text/event-stream` response.
This reserves the exact comment line `:covia-relay-probe` terminated by LF for
downstream disconnect probes. The relay must insert it only between complete
lines. These probes cannot establish provider activity, so they do not
increase `received` or reset the silence timer. Other comments, including
provider keep-alives, still count. Without the header all bytes count as
before. A proxy must preserve the header. The parser sees the original bytes.

A provider that refuses a request only because it asks for a stream (HTTP 400
naming the parameter `stream`, as OpenAI answers for some models until an
organisation is verified) has run nothing, so it is asked once more without
one; such a reply shows no progress until it is complete.
A reply is whole only when the provider says it is finished: a stream that ends
before that, or holds an error, fails the call, and nothing of it is returned.

The operation sets no limit on how long a reply may take. Its caller decides:
cancelling the call closes the connection to the provider, before it has begun
to answer or after. A call that is over, however it ended, leaves no
connection open. An agent gives up once the model has been silent for its
`llmTimeoutMs` ([AGENT_LOOP.md §3.4](AGENT_LOOP.md)).

Apart from that, a call is sent to its provider once, whichever provider it is. One that fails
is not sent again, since the provider may have run it and charged for it: the
caller decides whether to retry. A call the provider did not answer, or
answered with an error, fails with a code that says what became of it:

| `errorCode` | What happened |
|---|---|
| `model:not-sent` | No connection was made (an unknown host, a refused connection, a failed TLS handshake, no connection in time), or there was no API key to send, so the provider received nothing and sending it again is safe |
| `model:no-response` | The connection was made, and it broke or the time ran out before the answer was complete. The provider may have run the request and charged for it |
| `model:provider-error` | The provider answered with an HTTP error, or reported one part-way through its reply |

`info` holds `provider` and `model`, and for `model:provider-error` whatever of
these the answer gave:

| `info` | Value |
|---|---|
| `httpStatus` | The HTTP status; absent for an error part-way through a reply |
| `providerCode` | The error's own `code`, a string or a number, else its `type` |
| `providerMetadata` | The error's `metadata`, when it is an object |
| `retryAfter` | The seconds the answer's `Retry-After` asks the caller to wait |

`reason` says what stopped the call, in the same words for every provider, where
it is something the caller or the operator can act on:

| `reason` | What to do |
|---|---|
| `no-api-key` | Store a key for the provider: none was given or found (`model:not-sent`) |
| `api-key-refused` | Replace the key: the provider did not accept it |
| `model-not-found` | Check the model id and the `url` |
| `rate-limited` | Wait, for `retryAfter` seconds when it is given. Some providers refuse a used-up account the same way, which waiting does not lift: `providerCode` tells them apart, such as OpenAI's `insufficient_quota` |
| `context-too-large` | Send less: the request is larger than the model takes |

The message is complete without them ([ERRORS.md](ERRORS.md#messages)). An agent
task, chat, query or summary that made the call fails with the same code and
`info`. One whose agent stops waiting first (`llmTimeoutMs`) fails with
`model:no-response`, its `info` holding only the `model`. Any other failure,
such as a complete answer that cannot be read or that holds no answer, has no
code.

These defaults apply to every id that starts with `claude-sonnet-5-`,
`claude-opus-5-`, `claude-haiku-5-` or `claude-fable-5-`, in the catalog or not.
Other models retain the portable system-message path and provider thinking
policy. `cache:false` disables all cache breakpoints, including automatic
caching. Automatic caching is opt-in because Covia already selects conversation
boundaries; enabling it suppresses the explicit conversation marks to avoid
exceeding the provider's four-breakpoint limit. One-hour caching may change
provider charges.

LangChain4j gives a system message sent inline no `cache_control`, so the
explicit marks reach system messages this way: a request that ends in a marked
system message, such as a loaded skill's body after its `skill_load` result,
carries that mark with the provider's automatic breakpoint, which lands on the
request's last block, in place of an explicit one; a marked system message
elsewhere passes its mark to the message before it. A request therefore holds
no more breakpoints than it has marks. In the portable form a system message
travels inside a user message, which takes the mark itself.

Claude through OpenRouter (an `anthropic/` model id under `openrouter`) uses
OpenRouter's automatic caching: the request carries a top-level
`cache_control`, with a `ttl` when `cacheTtl` is `1h`, and the provider places
one moving breakpoint on the request's last cacheable block. That path speaks
OpenRouter's OpenAI-format API, so explicit `cacheMarks` and the other options
above do not apply to it. `cache:false` sends no `cache_control`, and one given
in `providerOptions` is sent as it is. Other vendors through OpenRouter cache
as their provider does.

For example, an agent can set:

```json
"modelOptions": {
  "cacheTtl": "1h",
  "automaticCaching": true,
  "thinkingPrefixMismatch": "error"
}
```

The binding policy uses LangChain4j's public beta-header and custom-parameter
facilities. It merges `thinking.block_binding` with `providerOptions`, with the
explicit model option taking precedence; existing effort settings remain intact.
The adapter exposes `inputTransformations` from the SDK's raw response metadata
for diagnostics. Thinking replays on both tool-use and final-answer turns,
including blocks with an empty thinking string and a nonempty signature. A reply
may open with several blocks in a row, and each goes back as it came, in order.
Thinking that follows the result of a tool Anthropic itself ran is left out, as
that result is. A message stored by an earlier version with two blocks joined
into one goes back without its thinking, since Anthropic refuses the joined
signature.

`thinkingPrefixMismatch` applies only with adaptive thinking. Explicit
`providerOptions.thinking` modes such as Sonnet 5.5's `between_tools` and
Haiku 5.5's `disabled` pass through without adding binding controls or their
beta header (#563). Sonnet 5.6 takes only `adaptive` and answers any other type,
`temperature` and `top_p` with a 400; its effort defaults to `medium`, where
Sonnet 5.5's is `high`. If thinking is unspecified, `drop`/`error` selects adaptive
thinking and applies the requested binding policy.
An explicit native `providerOptions.thinking.block_binding.prefix_mismatch_behavior`
is preserved; the generic option fills it only when absent. Existing agent
thinking modes, budgets, display options and cache opt-outs remain authoritative.

Anthropic usage includes `tokens.cacheWrite5m` and `tokens.cacheWrite1h` when the
provider reports its TTL split. These supplement `cacheWrite` (the aggregate),
not additional tokens to add to it. Measured zeroes are retained; missing fields
mean unreported usage. The split is preserved in inference, cycle and session
usage. LangChain4j currently exposes these counters through raw response metadata;
Covia reads that report without changing the SDK transport or message codec.

#### Upstream audit (2026-11-19)

[LangChain4j 1.22.0](https://github.com/langchain4j/langchain4j/releases/tag/1.22.0)
adds [automatic caching and TTL support](https://github.com/langchain4j/langchain4j/pull/6598).
It also contains native mid-conversation system messages and the earlier
[signature-only thinking fix](https://github.com/langchain4j/langchain4j/pull/6246).
Inspection of the 1.23.0 `langchain4j-anthropic` source artifact found no
native compaction or inline tool-change content types. Its mapper still combines
multiple thinking texts/signatures into one pair, so it cannot guarantee lossless
replay of arbitrary signed block sequences.

[Upstream fix #7187](https://github.com/langchain4j/langchain4j/pull/7187) proposes
ordered assistant-block retention for synchronous, streaming and batch responses.
Until it is released Covia reads several blocks from the raw response, and puts
them into the request itself. The reserved `preserveThinking` option remains
disabled pending upstream support.

The SDK also ignores cache attributes on native mid-conversation system
messages; [upstream fix #7186](https://github.com/langchain4j/langchain4j/pull/7186)
has been submitted. Covia retains the existing earlier conversation breakpoint
until this capability is available in a supported dependency. The five-minute
default and production prefix-mismatch policy are unchanged.

The remaining work belongs upstream, before enabling the reserved options:

1. Preserve ordered thinking and redacted blocks, including empty text and exact
   signatures, with backward-compatible `AiMessage` attributes. Test round-trip
   conversion through synchronous, streaming and batch paths.
2. Add signed compaction response/request blocks, associated stop reasons and
   typed compaction configuration. Verify exact replay before Covia uses a
   compaction response to replace conversation history.
3. Add native system-message tool-addition/removal blocks and associated beta
   configuration, with equivalent round-trip coverage.

Enabling reserved options currently fails explicitly. Raw compaction requests
through `providerOptions` are also rejected because receiving a successful
response without preserving its compaction block would lose continuation state.
Existing context-budget handling and text tool-change notices remain available.

Some gaps in LangChain4j 1.23.0 affect how a response is read:

1. Its Anthropic mapper reads stop reason `refusal` as `OTHER` and exposes
   neither the provider's stop reason nor its `stop_details`, so Covia reads
   both from the raw response metadata.
2. An OpenAI-format response with no choices, which some compatible providers
   send holding only an error, arrives as an `InternalServerException`, the
   exception an HTTP 5xx raises. A 5xx carries the HTTP
   answer behind it and this does not, so Covia reads one without an HTTP
   answer as a response that holds no answer, which fails the call, and a 5xx
   as the provider failing. An error such a response holds reaches Covia only
   in the exception's own text, which is never passed on, so the failure does
   not say what the provider said.
3. Its Anthropic and Ollama mappers read a response's content without checking
   that it has any, so a successful one that holds only an error arrives as a
   `NullPointerException`. Covia reads that too as a response that holds no
   answer.
4. Its streaming models for Ollama, and the listener its JDK transport hands
   every model, can close a connection only once the response has begun, and
   say nothing of one that ends early. Covia's transport
   (`ModelHttpClientBuilder`) runs them all on that client's own publisher,
   which does both.
5. Its OpenAI-format model always sends `stream_options`, which Mistral's API
   does not define. Covia leaves it out of requests to Mistral.
   Two more rules of Mistral's are kept for it. A system message can't follow a
   tool's result, so its serving operation declares `systemMessages: "single"`.
   Some of its models take only tool-call ids of nine letters and digits, so an
   id of another form, which the venue or another model made, goes out as one.
6. That model reads a message's `content` only as a string, so Mistral's list
   fails it; it drops the members of a tool call it doesn't know, Gemini's
   `extra_content` among them; and it sends no empty `reasoning_content`, which
   DeepSeek needs. Its own Mistral client reads the list but has no custom
   request fields, so `providerOptions`, `reasoning_effort` included, could not
   reach the provider. Covia changes the request and response bodies of these
   three providers instead (§5.4).

### 5.4 One provider's own rules, and what it wants back

What holds for one provider and not for the others lives in that provider's
class (a `ChatProvider`): its endpoint, how its model is built, where system
messages go, parameters it needs, and what it wants back with its replies. The
code that runs a call asks that class wherever providers differ. Two things stay
outside it: Ollama's address, which a venue configures, and the reading of stop
reasons, which follows the type of response LangChain4j returns.

A reply holds the answer, which is for Covia, and sometimes something the
provider wants handed back on later calls so that its model can go on from
there: its reasoning, or a signature. Covia keeps that as it came, in the stored
message's `providerState` ([AGENT_CONTEXT.md §1.1](AGENT_CONTEXT.md)), without
reading it. It goes back only to the provider and model that gave it, is never
part of the answer or of a reply's progress, and is not written to the log. A
conversation that changes model leaves the earlier model's state behind.

| Provider | What it gives | What goes back |
|---|---|---|
| `anthropic` | Thinking blocks, signed or redacted | The blocks (§5.3 says which shapes) |
| `deepseek` | `reasoning_content`, text | The text. When the request offers tools and thinking is on, every other assistant message carries an empty one, since DeepSeek answers 400 to a message without it |
| `gemini` | `extra_content` on a reply's first tool call, holding a signature | The same on the same call. A call without one, which another model or the venue made, carries `skip_thought_signature_validator`, the value Google documents for it; Gemini 1 and 2 have no signatures and get neither |
| `mistral` | `content` as a list of thinking, text and other chunks | The list, in place of the text. A streamed list is joined from its pieces. The answer is the text in it |
| Any, on the Responses API (§5.5) | Reasoning, sealed or as text, once or more in a reply, and on some messages a `phase` | All of it, in its place among the reply's messages and tool calls, while the stored message still says what the reply did. Each reasoning item goes back as it came; to `openai`, as its sealed content and summary. LangChain4j keeps only the first sealed one, so Covia puts them in the request itself |

The rows for one provider are for Chat Completions, or Anthropic's own API. What
one API gave is left out of a call on the other. `openrouter` gives reasoning in
several forms on Chat Completions, and none is kept yet. `openai` gives none there, and neither does an endpoint a caller's `url`
names under it: Covia can't tell what is there. An endpoint that speaks one of
the forms above is called through that provider's operation, with its `url`.

These rules, and those of §5.5, follow the providers' documentation and
published schemas, and have been tested against local servers that answer as
those describe.

### 5.5 The Responses API

A provider with an endpoint in OpenAI's format has Chat Completions, and may
also have the newer Responses API. `model.options.responsesApi`, of a model
definition or of the serving operation it names, says which one a model's calls
use; a call's `modelOptions` can't. Anyone can author such a definition (§4.4)
and run an agent on it:

```json
"model": {
  "id": "grok-4.5",
  "provider": "v/ops/langchain/xai",
  "options": { "responsesApi": true }
}
```

| Provider | Responses API | When the option isn't set |
|---|---|---|
| `openai` | Yes | Used for ids that start with `gpt-6`, since some of those models take tools only there, and at OpenAI's own endpoint for ids that start with `gpt-5`, since Chat Completions gives them tools only with their reasoning off. At an endpoint a `url` names, such as Azure's, which may not have it, GPT-5 stays on Chat Completions and doesn't reason when it has tools |
| `xai` | Yes. xAI calls its Chat Completions deprecated | Chat Completions |
| `deepseek` | Yes | Chat Completions |
| `mistral` | Yes, a public preview | Chat Completions |
| `openrouter` | Yes | Chat Completions |
| `ollama` | Yes | Ollama's own API |
| `anthropic`, `gemini` | No: a call to a model whose definition asks for it fails, saying so | Their present APIs |

Everything §5.3 says of a call holds on either API: tools, streaming and
progress, structured output, images, failures and their codes, and how a reply
that was declined or cut off is read. Ollama is the exception: it reports every
reply there as complete, so one cut off at its limit has the `finishReason`
`stop`, not `length`.

Each call sends the whole conversation with `store: false`, so that the provider
keeps none of it. A reply may hold commentary as well as its final answer. Its
`content` is then the answer alone; the text so far, in `progress`, holds both.

`providerOptions` take the names of the API in use. On the Responses API, those
of Chat Completions that have a counterpart are translated, so that an agent
saved with them goes on working:

| Chat Completions | Responses API |
|---|---|
| `reasoning_effort` | `reasoning.effort` |
| `max_completion_tokens`, or else `max_tokens` | `max_output_tokens` |
| `verbosity` | `text.verbosity` |
| `response_format` | `text.format`, with the fields of `json_schema` beside its `type` |
| `tool_choice` naming a function | The same, with `name` beside its `type` (one of type `allowed_tools` is not translated) |
| `thinking: {"type": "disabled"}`, for `deepseek` | `reasoning.effort`: `none` |

A field given in the new form wins over the old one. `audio`,
`frequency_penalty`, `function_call`, `functions`, `logit_bias`, `logprobs`,
`modalities`, `n`, `prediction`, `presence_penalty`, `seed`, `stop` and
`web_search_options` are not translated: they go out as they are, and OpenAI's
Responses API doesn't define them, so it may refuse the call. Other providers
differ. `ollama` takes `providerOptions` on this API only.

GPT-5 and GPT-6 take `temperature` and `topP` only without reasoning, so on the
Responses API a call that sets either runs with its reasoning off, unless its
`providerOptions` set the effort. GPT-6 Astra, and Sol from 6.1 on, can't turn
their reasoning off, so OpenAI refuses such a call to them.

### 5.6 Images and PDFs in a message

A user message's `content` is a string or a list of blocks:

| Block | Form |
|---|---|
| Text | `{type: "text", text}` |
| Image | `{type: "image", source}` |
| PDF | `{type: "document", source}` |

`source` is `{type: "asset", ref, mediaType?}`, naming stored content (an asset
hash, a workspace, file or DLFS path, or a DID URL) that is read when the call
is made, under the caller's authority; or `{type: "base64", mediaType, data}`,
holding it. A reference is preferred: the job record keeps the input, and an
inline file with it. A `document` is a PDF and nothing else.

An image's `source`, of either kind, may add `detail`, which says how closely
the model looks at that image: `low`, `auto` or `high`, anything else being
refused. Without it the request says `low`, the cheapest, which can be too
coarse for small print. It is sent as the image's `detail` in OpenAI's formats,
both Chat Completions and Responses, and what the provider makes of it is the
provider's affair. Anthropic's API and Ollama's own have no such setting: there a
valid `detail` changes nothing.

Each provider gets a PDF in its own form, or the call fails before anything is
sent. The forms below are for Chat Completions or a provider's own API; on the
Responses API (§5.5) those that take one get an `input_file`:

| Provider | PDF | What its model reads |
|---|---|---|
| `anthropic` | `document` | Each page's text and an image of the page |
| `openai` | `file` | The same, on a model that takes images |
| `gemini` | `image_url` with a PDF data URI. Google doesn't document this; its endpoint is reported to refuse a `file` | Not documented for this endpoint |
| `mistral` | `document_url` | The text Mistral's OCR finds and, on a model that takes images, the images in it. When the OCR can't read the file, the model answers without it |
| `openrouter` | `file` | The PDF where the model can read one; else the text of OpenRouter's parser, which may charge for each page |
| `xai`, `deepseek`, `ollama` | Refused | xAI and DeepSeek take a file only by an upload made beforehand or, for xAI, a public URL in another API; Ollama takes images only |

Limits on size and pages are the provider's own. These forms have been tested
against local servers, not yet the providers themselves.

## 6. Discovery

`llm:models` enumerates the catalog instead of a Java table. It accepts the
existing optional provider filter. Enumeration is recursive because model ids
may contain `/`. The `models` vector of ids is retained for compatibility;
`entries` carries the operation definitions:

```json
{
  "providers": [{
    "op": "v/ops/langchain/anthropic",
    "provider": "anthropic",
    "ready": true,
    "default": "v/models/anthropic/claude-sonnet-5-6",
    "recommended": { "balanced": "v/models/anthropic/claude-sonnet-5-6", "...": "..." },
    "models": ["claude-sonnet-5-6"],
    "entries": [{
      "op": "v/models/anthropic/claude-sonnet-5-6",
      "id": "claude-sonnet-5-6",
      "name": "Claude Sonnet 5.6",
      "budget": { "bytes": 800000 },
      "options": { "toolCalling": true },
      "tags": ["balanced"],
      "aliases": []
    }]
  }]
}
```

Readiness stays caller-relative (a provider key that the caller's model calls,
which for an agent are its harness's, may use where the profile's calls go;
a local server's live reachability) and is
computed per serving profile, since two deployments of one vendor can differ.
The endpoint and secret-name convention come from that profile's operation,
not a provider-name branch in Java.

Discovery treats maps with an `operation` facet as model leaves, groups aliases
by asset hash, and leaves a definition discoverable even when its serving
profile cannot be resolved. Strong operator-entry diagnostics and pagination
can be added when catalog sizes justify them; the built-in catalog remains a
small boot-time snapshot.

### 6.1 The provider's own list

The catalog holds the models the venue knows. With `live: true` and one
`provider`, `llm:models` also asks that provider which models it lists now for
the caller's key, and adds them to the provider's entry:

```json
{ "provider": "openai", "live": true }
```

```json
"availableModels": [
  { "id": "gpt-6.1-terra", "name": "gpt-6.1-terra" },
  { "id": "gpt-7-preview", "name": "gpt-7-preview" }
]
```

| Field | Meaning |
|-------|---------|
| `id` | The provider's id, as a call's `model` takes it. It need not be in the catalog: a call to the provider's `op` with this `model` runs it, with its family's options where it has one (§5.3, §5.5) |
| `name` | The provider's name for the model (`display_name`, `displayName` or `name`, the first it gives), or the `id` when it gives none |

The list is the provider's, in its order. Covia leaves out models that take no
chat, as far as it can tell from the listing, and what it leaves out can change.
Most providers list an id and little else, so a model that takes no chat may
still be there, and fails when called. Being listed is the provider's word:
OpenRouter gives every key the same list, whatever the account allows. The list
says nothing of a model's budget or tools. The rest of the answer is the
catalog's, as without `live`.

- **It is never stale.** Nothing is kept between calls. The operation fails
  when `live` has no `provider`, the provider is not in the catalog, the caller
  has no key, a grant is missing, or the provider can't be reached, answers
  with anything but HTTP 200 (a redirect included), or gives a list that can't
  be read whole. A failure names the provider and the HTTP status, never the
  provider's text.
- **The caller's own authority.** The key is the caller's secret of the
  provider's conventional name (`keySecret`), and the caller needs `secret/use`
  on it for the provider's endpoint and `outbound/http/get` on that endpoint.
  `ready` asks whether an agent's harness can make its model calls; `live`
  sends a key, so an agent that calls it as a tool needs these grants in its
  own caps and gets nothing from its controller's.
- **The provider's own endpoint only.** The request goes to the built-in
  provider's fixed address and takes no `url` or `apiKey`. A serving profile
  with an address of its own, such as an Azure deployment, has no live list.
- **Without `live` nothing changes**: no request is made for a hosted provider.

| Provider | Asked | Notes |
|---|---|---|
| `openai`, `xai`, `mistral`, `deepseek`, `openrouter` | `GET <endpoint>/models`, the key as a bearer token | One page. `name` is the one Mistral, DeepSeek and OpenRouter give |
| `gemini` | The same, at Google's endpoint for OpenAI's format | Ids lose the list's `models/` prefix, as the catalog's have none |
| `anthropic` | `GET /v1/models`, the key in `x-api-key` | Paged, 1000 to a page, and every page is read; more than 20 pages fails. `name` is the `display_name` |
| `ollama` | Nothing more: the `installedModels` of the venue's Ollama | Fails when Ollama can't be reached |

The plain catalog reads work too: `covia:list v/models` is the serving
profiles, `covia:list v/models/anthropic` the models, and `covia:read
v/models/anthropic/claude-sonnet-5-6` the asset. Namespaced providers require
deeper listing or `llm:models`' recursive enumeration.

## 7. Seeding and publishing

The venue ships its known models as generated assets. The filesystem-safe
`adapters/langchain/model-catalog.json` manifest states serving-operation
resources, model ids, names, model-specific defaults, facets and tags. At
install time the generator reads
the serving operation resource, materialises its complete operation contract
into each model asset, applies the manifest entry and installs the result
under `v/models/`. Provider ids are data inside the manifest, never resource
filenames (`qwen2.5:7b.json` is not a portable filename).

Generation is deterministic:

1. Copy the provider's `operation` map and execution-relevant top-level facets
   other than `model`.
2. Shallow-layer the manifest's model-specific defaults over the provider's
   `operation.default`, then set `default.model` to the manifest's exact id.
3. Replace optional presentation fields (`name`, `description`) from the
   manifest.
4. Build the model facet from `{id, provider}` plus the manifest's options,
   budget and tags. Provider-level behaviour remains reachable through the
   reference rather than being copied into this facet.

The same inputs produce the same metadata hash. A generated asset changes
when either its provider contract or its model manifest entry changes.

The generated metadata is stored in CAS before both its canonical catalog
entry and adapter mirror are declared, just like skills and templates. The
former Java provider/default/model table has been removed; runtime defaults
and discovery now come exclusively from declared assets.

An operator publishes a model by storing the asset and writing its metadata at
the catalog name while authenticated as the venue identity (`asset:store`,
then `covia:write w/global/models/...`, which `v/models/...` shows) — the
operator form of the same CAS plus declaration performed at boot. A user publishes an owned operation under
`/o/`.

Ollama is the case where model facts may be discovered rather than known, but
a caller's `agent:create` must not mutate venue-global catalog state: its URL,
installed models and capabilities can be caller- or deployment-specific. A
live probe may enrich that response or advise the caller; durable publication
goes under the caller's `/o/`, or into `v/models/<serving-profile>/` only by an
explicit operator action. `toolCallingByModel` remains the fallback until a
declared asset supplies the fact.

## 8. Compatibility

- `llmOperation: v/ops/langchain/<provider>` with a bare `model` keeps
  working unchanged; `byModel` keeps answering for it.
- A provider-operation call that omits `model` keeps its current default. That
  runtime default now lives in `operation.default.model`; a JSON Schema
  `default` alone is not a dispatch default.
- Templates do not change. A template that leaves `llmOperation` unset gets
  the venue default, which is now a model asset.
- A template or caller that explicitly supplies `model`, `url` or `apiKey`
  continues to override the selected model asset's defaults. Gates, if any,
  decide whether that effective input is authorised.
- `config.modelProfile` keeps its meaning as the agent's last layer.
- Remote venues without a `v/models` region are addressed by their provider
  operations, as now. A remote DID reference still fetches a definition for
  local execution; remote execution remains explicit through `grid:run`.

## 9. Implementation

V1 deliberately adds no model registry service or model-specific execution
subsystem:

1. `AAdapter.installModel` validates and declares paths under `v/models/`;
   bootstrap and the existing adapter mirror publish them.
2. `LangChainAdapter` reads one manifest, layers it over complete provider
   operation resources, and stores deterministic model-operation snapshots.
3. `AbstractLLMAdapter.resolveModel` follows `model.provider` once and returns
   the effective id, execution profile and assembly profile. Caller overrides
   select the corresponding provider `byModel` entry rather than retaining the
   preset model's facts.
4. `llm:models` walks `v/models/` recursively and adds caller-relative secret
   readiness or Ollama reachability. It contains no provider/model table.
5. Legacy provider ops carry `operation.default.model`, while the venue default
   points at the Sonnet model asset.

## 10. Open questions

- **Snapshot refresh.** V1 intentionally materialises the complete provider
  operation contract into every generated model asset. That keeps dispatch,
  MCP listing, validation and secret redaction self-contained, at the cost of
  new model hashes when the provider contract changes. Revisit generic
  operation inheritance only if generated snapshots become operationally
  expensive; do not introduce model-only inheritance.
- **Catalog encoding.** V1 rejects provider ids outside the safe grammar in
  §4.1. If a real provider requires more, define and test one reversible
  encoding across lattice paths, DID URLs, REST and SDKs before widening the
  validator.
- **Retirement.** A `deprecated` flag on the facet (with a `replacedBy`
  path) would let `agent:create` advise and `llm:models` filter. Cheap, but
  not needed to land the catalog.
- **Price and limits.** Published token prices can sit on the model facet when
  they describe a provider offering. Rate limits are usually facts about a
  serving deployment, account or operation and belong there instead. Nothing
  consumes either yet, so add them with their first policy or accounting
  consumer rather than guessing one shared shape now.
