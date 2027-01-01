# Changelog

All notable changes to Covia are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and the project aims to follow [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Covia is pre-1.0, so minor versions may include breaking changes.

## [Unreleased]

### Migration

- [Social rooms](venue/docs/adapters/SOCIAL.md#upgrading-an-existing-venue) use 48-digit signed event IDs. Earlier rooms stay in a private archive and the active directory starts empty.
- The first start on a 0.12 store upgrades it (venue version 5), and 0.12 then refuses to open it. Back up the store and its keys, with the venue stopped, before upgrading: restoring that backup is the only way back.

### Added

- A venue can listen on several explicit IP addresses on one port with [`bindAddresses`](venue/docs/CONFIG.md#network-binding).
- Connected peers discover public Social profiles and follows, with hosted-user opt-in and a bounded `social/public/directory` read under `p2p/read`.
- Joining a public room fetches earlier posts over an authenticated inbound connection, even when the publisher cannot be dialled.
- Hosted agents can read, wait and post in joined public P2P rooms through `social/public/room` with explicit per-room grants.
- Joined P2P nodes can exchange public Social profiles, feeds and rooms and retain them across restarts.
- `social/room` adds local rooms with signed posts, replies, filtered history and resumable waits.
- A `convex:query` or `convex:transact` answer that carries an error has a `hint` saying what to do next.
- Owners can write private descriptions and handling instructions for tokens and agents with `identity/set`. Authorised local agents can look them up with `identity/get` and `identity/read`.
- `logging.jobs`: one log line per job status change on the `JOBS` logger (operation, caller, status, duration; never content), for log pipelines such as Azure Monitor (#754).
- Bundled model catalogue adds GLM as Mistral serves it, `zai-glm-5-4`, `zai-glm-5-3` and `zai-glm-5-3-flash`.
- An image in a message to a model takes `detail` (`low`, `auto` or `high`) in its `source`, for providers with OpenAI's API (#930).
- `dlfs:renameDrive` (`v/ops/dlfs/rename-drive`) renames a drive.
- `langchain:models` with `live: true` and a `provider` asks that provider which models it lists for the caller's key, as `availableModels: [{id, name}]`, and fails when it can't (`venue/docs/MODELS.md` §6.1).
- `langchain:openai` calls GPT-6 models through OpenAI's Responses API.
- A model definition's `responsesApi` option also calls xAI, DeepSeek, Mistral, OpenRouter and Ollama models through their Responses API; their defaults are unchanged (`venue/docs/MODELS.md` §5.5).
- `p2p/saved`, `p2p/save` and `p2p/forget` keep private node references and optional names per principal, even with networking off.
- Access tokens show when each was last used, to the hour: `lastUsed` in `token:list`, `mcp:list-tokens` and at `x/token` (#765).
- `mcp:tools-list` includes each tool's `annotations` (#772).
- A call a remote MCP server refuses for its credential fails with `errorCode` `mcp:credential-refused` and `info` `{server, httpStatus}` (#771).
- A call to a tool on a remote MCP server that ends without an answer says whether the tool may have run: `errorCode` `mcp:not-sent` or `mcp:no-response`, with `info` `{server}`.
- Cancelling the job of a call to a tool on a remote MCP server ends the call, and tells the server with `notifications/cancelled`.
- `mcp.outboundToolCallTimeout`: the most a venue waits for a tool on a remote MCP server, an hour by default.
- Opt-in temporary Convex peer with scoped agent controls, in-process queries and transactions, and optional loopback TCP.
- Relay for embedders: a venue nothing can connect to keeps a link open to a public server and answers requests passed down it, MCP included (`venue/docs/RELAY.md`) (#608).
- Embedders can supply the MCP server their venue serves at `/mcp`, adding tools to the venue's or replacing them.
- Access tokens work on A2A endpoints: one made with `access.a2a: {}` opens the endpoint of each agent its caps let it ask, and reaches the tasks it started there and those its caps let it read.
- An access token may read, follow, continue and cancel what it asked an agent without any `job` ability; the job's record names the token in `askedWith`.
- What is done through a callable says so and who called it: `calledThrough` on job records, notifications, `auth:whoami` and audit events (`venue/docs/CALLABLES.md`).
- `notify/wait` holds a call open until there is a notification, and rooms can be followed through their `source`, so agents and tools can react to each other's posts without a schedule (`venue/docs/AGENT_NOTIFICATIONS.md`).
- The `notify` adapter keeps shared notification history with subscriptions, polling, session digests and independent read and archive actions (`venue/docs/AGENT_NOTIFICATIONS.md`).
- `notify:send`: an agent tells its owner something that needs no answer, and replaces or withdraws (`notify:withdraw`) what it sent; `adapters.notify.maxUnread` limits how many wait unread (#793).
- A person is notified when a human request to them opens and when it expires unanswered.
- `websocket` adapter: agents and users keep WebSockets open to other servers (`websocket:connect`, `send`, `receive`, `list`, `close`); messages can wake the agent session that opened the socket, run an operation each, or wait to be read. Abilities `websocket/manage`, `websocket/send` and `outbound/websocket`; setting `adapters.websocket.maxPerUser`.
- A failed job may carry `info`, an optional map of structured facts beside `error` and `errorCode`, and a failed `/run` returns its job's `errorCode` and `info`.
- A failed model call says whether the provider got it, as `errorCode` `model:not-sent`, `model:no-response` or `model:provider-error`, and `info` holds the provider's `httpStatus`, `providerCode`, `providerMetadata` and `retryAfter`, and a `reason` such as `no-api-key`, `rate-limited` or `context-too-large` (#785, #792).
- A job refused for want of authority has `errorCode` `capability:denied`, or `capability:refused-by-rule`, and `info` `{resource, ability}`.
- A request to a person that is declined or expires has `errorCode` `hitl:rejected` or `hitl:expired`.
- An agent's timeline marks a failed cycle's entry `failed: true`.
- A recorded tool call, and the live `tool:start` event, name the `operation` they ran, for a tool that runs one.
- A `convex` call that never reached its peer, or was refused it, has `errorCode` `convex:not-sent`.
- `dlfs:renameDrive` refusals have `errorCode` `dlfs:drive-exists` or `dlfs:drive-configured`.
- `job:cancel` takes a `reason`, which becomes the job's error, as the REST route does.
- Agents' live events show a reply as it is written: `inference:progress` carries the text so far, and says that the model is still working while there is none (#651).
- A user message to a model may hold a PDF, as a `document` block with inline or stored content; a provider that takes none fails the call (`venue/docs/MODELS.md` §5.6). Not yet tried with real providers (#860).
- A response or tool schema reaches the model with its properties in the order `required` lists them (#861).
- Model operations take `stream: true` to publish the reply as job progress while it is written (#651).
- A reply that breaks off, or that someone stops, stays in the session as far as it got, marked `interrupted`, and the model is told (#651).
- Model streams recognise the optional `Covia-Relay-Probe: v1` header so relay disconnect checks cannot keep a stalled provider active (#651).
- `agent:cancelTurn` (`v/ops/agent/cancel-turn`) stops the turn an agent is running in one session, or one tool call of it, without suspending the agent (#728, #778, #782).
- `agent:compactSession` takes `keepLoads`, the keys of the agent's own loads (skills, data, tools) to keep: the others are dropped with the compacted conversation and listed in `droppedLoads`. Without it every load stays, as before.
- A job started by a scheduled event names it in `schedule`, the event's `id` (#701).
- `GET /api/v1/status` reports `venueVersion`, the venue's schema version (#790).
- Bundled model catalogue adds `claude-opus-5-6`, `gpt-6.3-astra`, `gpt-6.2-sol`, `gpt-6.1-terra` and `gpt-6-luna`, and OpenRouter's `anthropic/claude-opus-5.6`, `anthropic/claude-sonnet-5.6`, `openai/gpt-6.3-astra` and `openai/gpt-6.2-sol`.
- Bundled model catalogue adds `gemini-helium`, `gemini-4-neon`, `gemini-4-carbon`, `deepseek-flash`, `grok-4.7`, `mistral-5-flash` and `mistral-5-nano`, and OpenRouter's `google/gemini-helium`, `deepseek/deepseek-v4.1-flash` and `mistralai/mistral-large-4-0`.
- The model catalogue's `mistralai/mistral-medium-latest`, which OpenRouter doesn't list, is now `mistralai/mistral-medium-3-5`.
- Bundled model catalogue drops `grok-build-0.1`, which xAI no longer serves, and recommends `grok-4.7` for coding in its place. Mistral's coding and reasoning recommendations are `mistral-large-latest`: Mistral is retiring Codestral and Magistral.
- OpenRouter's `anthropic/claude-sonnet-5.5` has the 400,000-byte context budget of the other Claude models there. It had 128,000.
- Bundled model catalogue adds `claude-sonnet-5-6` and `claude-fable-5-2` (long-running), updates OpenRouter's Claude entry to `anthropic/claude-sonnet-5.5`, and defaults Ollama to `qwen2.5` (#788).
- Rules: a user places a requirement on a resource of its own, a gate operation or a url prefix, that every use of it must satisfy whatever grant let the request in: the user's agents and access tokens are bound, the user acting directly is not (`rule:create`, `update`, `delete`, `list`, needing `rule/manage` from the user acting directly; view at `x/rule`; `venue/docs/RULES.md`).
- Standard gate `v/ops/rule/gates/owner` passes a request the owner of the resource makes in person, through an access token of their own unless `present: "direct"`, and callers it lists; a capability gives its gate settings as `nb.args`.
- `token:create` and `mcp:create-token` take `issuer`, the principal the token acts as: a user names one of their agents, and the token is that agent, bounded by its caps and never the user in person (`venue/docs/ACCESS_TOKENS.md`).
- A rule that lists an agent lets through whatever acts as it: its access tokens, calls of its callables and agents it controls. The owner says who may make those with rules of their own (`venue/docs/RULES.md`, Listing an agent).
- **Breaking:** changing a token that acts as a user (`token:update`, `mcp:update-token`) needs the user in person, as receiving its bearer does: an agent or a delegate under `admin/sudo` no longer changes one.
- Rules bind whatever state the `rule` adapter is in: stopping it, or its failing to start, lifts none.
- A gate is told `request.inPerson` and `request.direct`: whether the request's authority is a user present in person, and whether that user acts directly.
- A capability gate, on a grant or a callable, is also told the resource and ability being checked (`with`, `can`), where a value would be sent (`destination`), and the request making the use (`request`): whose authority applies, who called into it, whom it authenticated as, how it entered, and which of the resource owner's access tokens or callable it came through (`venue/docs/UCAN.md`).
- A venue `timezone` in config, defaulting to the host's, and a user `timezone` setting (`user:update-config`, `user:set-config`, ability `user/config`, operators `admin/user/config`): an agent is told today's date in its owner's zone, else the venue's, and the date line names the zone and its offset. `/api/v1/status` reports the venue's zone (#801).
- Sessions carry their own settings, applying in that session in place of the agent's: `agent:updateSession` changes them (`set` some, `remove` others) and `sessionConfig` on `agent_request` / `agent_chat` sets them when a session is created, both with the authority `agent:update` needs. The first is `accepts`, who may talk to the agent in that session and add to it, over A2A `contextId` too.
- An agent session can run on a model of its own: `llmOperation`, `model` and the model's endpoint, key, options and profile are session settings too.
- `GET /api/v1/assets?scope=own&expand=metadata` lists the caller's own assets with each one's metadata, as the venue catalogue listing does (#795).
- Plain Kubernetes manifests and a guide for running a venue on a cluster (`deploy/kubernetes`).
- Azure reference deployment: a venue on Container Apps behind Front Door, with Key Vault, ACR, Azure Files, Azure OpenAI, PostgreSQL, Content Safety and Azure Monitor, scripted and updated on each qa publish (`deploy/azure/container-apps`) (#752).
- `seed` can be read from an environment variable or a file (`{"env": …}`, `{"file": …}`), as `etch.key` can, so a venue's identity can come from a Kubernetes Secret or any other secret source.
- `hitl:list` items carry `from`: who asked and how the request reached the inbox, worded for the reader.
- `covia-kubernetes` module: agents get, list, apply and delete objects, read pod logs, scale and restart workloads, wait until an object is ready or deleted, survey a cluster for what it runs and what is wrong in it (`overview`, `health`), and write Secrets whose values are generated in the venue, on Kubernetes clusters the operator declares (`adapters.kubernetes.clusters`, abilities `kubernetes/read` and `kubernetes/write`).
- An agent on Claude Code is told who sent each message: the `[From …]` line a native agent sees comes first in the prompt, when a native agent would see it (#713).
- `tailscale` adapter: `tailscale:status`, `tailscale:peers` and `tailscale:whois` read the Tailscale daemon on the venue's host (ability `tailscale/read`; setting `adapters.tailscale.socket`).
- Docker `:dev` tag: the newest develop build, which the dev venue venue-test runs.
- `adapters.file.roots` replaces `file.roots`, so `venue:adapter/configure` adds, changes or removes file roots without a restart.
- Connection skills for Cloudflare, Vercel, Confluence, Zendesk, Shopify, Trello and Datadog. Confluence, Zendesk, Shopify and Datadog take the user's site from `w/connections/<provider>` in their workspace.
- `agent:create`, `agent:update` and `agent:updateSession` warn when different skills an agent starts with share a name, listing their paths; the first is still the one a name loads (#806).
- `allowedHosts`: the host names a venue answers to. A local venue (loopback bind, no `trustedProxies`) checks `Host` by default and refuses other names with 421, so a DNS-rebinding page cannot reach it.
- Skills for single cryptographic techniques: `hashing`, `ed25519`, `ecies`, `jwt` and `bip39`, in `v/skills/crypto`.
- Skills that explain without bringing tools: `bip39-details` and `slip10`, in `v/skills/crypto-details`, and `storage-encryption`, in `v/skills/venue` and `v/skills/crypto`.
- Eleven Convex reference skills in `v/skills/convex`, from accounts, contracts and costs to consensus, opened by the `convex` skill, which is now in `v/skills/root`.

### Changed

- An anonymous caller reads its job's status and result by the job's id, at `GET /api/v1/jobs/{id}` too.
- **Breaking:** listing anonymous callers' jobs needs `job/read` on their `j/` by every route; an `auth.public.caps` that grants `crud/read` there no longer covers it (`venue/docs/JOBS.md`).
- `crypto:verify`, `crypto:encrypt` and `crypto:jwt-verify` take a `did:key` or multibase key as `accountKey`, besides the raw key.
- The `crypto` skill is now in `v/skills/root`, so agents that list it find it. It now brings only the key operations; hashing, signing, encryption, JWT and recovery phrase operations come with the skill for each, which an agent loads next.
- The `convex` skill brings `crypto:generate-key` instead of the deprecated `convex:generate-key` and `convex:sign`; the `covia` skill names `convex` and `convex-peer` instead of opening `v/skills/convex`.
- An agent's turn may take 100 rounds of tool calls, not 30, unless the venue's or the agent's `maxToolIterations` says otherwise; a value that is not a whole number from 1 is refused on create and update (`venue/docs/CONFIG.md`) (#694).
- **Breaking:** `file:copy` refuses a folder that holds anything. It made an empty folder and reported success.
- An expired connection says to connect again only when the provider refused to renew it; after any other failure it says to try again.
- Java 25 (25.0.3 or later) is the recommended Java, and the one Covia is tested on. A venue on Java 21 to 24 still runs, logs a warning at startup, and is not maintained: on Java 21 to 23 a busy venue can stall.
- **Breaking:** `maxTokens` limits the reply with every provider, not Anthropic alone. A call or agent that already sets it for another one, which ignored it, is now held to it, and with most, Mistral included, hidden reasoning counts: a low limit can end a reply (`finishReason` `length`) before it has any text. Leave `maxTokens` out for the provider's own limit, or allow for the reasoning (`venue/docs/MODELS.md` §5.3). Not yet tried with real providers (#862).
- A model setting its provider cannot take fails the call with the reason before anything is sent, and `agent:create`, `agent:update` and `agent:updateSession` warn about it, as they do about one with an invalid value (`venue/docs/MODELS.md` §5.3) (#862).
- A2A answers and agent cards are `application/json`, as A2A 1.0 specifies for JSON-RPC, instead of `application/a2a+json` (#953).
- A2A agent cards say how to sign in, and whether a caller has to, and no longer carry `preferredTransport`, which A2A 1.0 removed (#947).
- A2A agent cards list skills: `a2a.agentInfo.skills` for the venue, `a2a.skills` in an agent's config, otherwise one made from the name and description (#947).
- **Breaking:** a venue's extended A2A card lists the venue's own skills before the caller's agents; an agent's entry has the tag `covia-agent` (#947).
- **Breaking:** A2A `SendMessage` waits for the task's answer, up to 120 seconds, as A2A 1.0 specifies. To be answered at once, send `"configuration": {"returnImmediately": true}` (#946).
- **Breaking:** an agent made from an imported A2A agent answers with its reply's text or data, as other agents do: `response` in `agent:chat` and `output` in `agent:request` held the whole A2A message or task, which is now in `reply` beside them. A reply with neither, such as a file, is still given whole.
- **Breaking:** A2A `SendMessage` answers `{"task": {...}}`, as A2A 1.0 specifies, instead of the task itself: read `result.task`. `GetTask` and `CancelTask` are unchanged.
- The venue's built-in default model is `claude-sonnet-5-6`, at the price of `claude-sonnet-5-5`; its reasoning effort starts at `medium`, not `high`. An agent that names a model keeps it.
- Default models: OpenAI `gpt-6.1-terra`, Gemini `gemini-helium`, DeepSeek `deepseek-flash`, Mistral `mistral-large-latest`. The recommended models follow, among them `claude-opus-5-6`, `gpt-6.2-sol`, `gpt-6-luna` and `grok-4.7`.
- **Breaking:** `langchain:openai` with a `url` and no `model` calls that endpoint's Responses API, which GPT-6 needs. Name a model where the endpoint has only Chat Completions.
- **Breaking:** an agent that names no model and sets `thinking` to `between_tools` in `providerOptions` is refused by Claude Sonnet 5.6. Remove the setting, or name `claude-sonnet-5-5`.
- `temperature` and `topP` on GPT-6 Terra, Luna and the first Sol turn their reasoning off, as on GPT-5.
- A Claude reply that never matched its schema (`schema_enforcement_failed`) fails the call, and none of its tool calls run.
- GPT-5 models at OpenAI's own endpoint use the Responses API, so GPT-5 agents now reason when they have tools. That takes more tokens and time: `providerOptions` `{"reasoning": {"effort": "none"}}` turns it off. `providerOptions` for them take that API's names. The old names that have a counterpart, such as `reasoning_effort`, are translated. **Breaking:** those that have none, such as `seed`, `stop` and `logit_bias`, need taking out of a saved agent (list in `venue/docs/MODELS.md` §5.5).
- A venue, embedded ones included, warns at startup on a JDK without the fix for CVE-2026-114938 (java4shell), which on x64 is in 21.0.13.1, 25.0.5.1 and 27.0.1.1, unless it runs with `-XX:-UseBASE64Intrinsics`. An embedding application can turn the warning off.
- A wrapper operation's job record follows the inner operation's rules: `grid:run`, `grid:invoke`, `user:sudo`, `callable:call`, `scheduler:schedule` and `websocket:connect` hide the `secretFields` the operation they run declares. When it does not resolve here, or another venue runs it, their record hides the whole `input` sent to it.
- An adapter whose operations run others says so with `AAdapter.passesOn`, and one that returns another job's output with `returnsOutputOf`, so their job records do the same (`venue/docs/ADAPTERS.md`).
- `adapters.p2p.peers` naming one node twice is refused: P2P stays off on such a venue until the list is corrected.
- A `remoteagent` call to an agent on the same venue follows its task by the task's updates, so it hears of them at once and no longer asks repeatedly (#847).
- The job record of `venue:adapter-configure` shows `config` as hidden; the caller still gets it in the result.
- A refused adapter setting is named by its path and the rule it breaks, without the value given; an entry the operator named, such as a bot, is named by its place among the others in alphabetical order (#887).
- DLFS listings, trees, file reads, stats and content streams each read a consistent version during concurrent edits, including through file roots.
- File moves and copies between aliases of one DLFS drive respect each root's configured subpath.
- Moves between independently opened handles on one live DLFS drive are atomic.
- DLFS upload conflicts and missing-file errors reflect the entry at commit time.
- Metadata edits on DID-scoped file paths preserve literal percent escapes.
- **Breaking for local venues** (loopback bind, no `trustedProxies`): with no `corsOrigins`, only pages of the person's own machine, of the venue's `baseUrl` and of Covia's apps (`https://app.covia.ai`, `https://preview.covia.ai`) may call the venue, instead of any (`*`). List every other hosted page, e.g. `"corsOrigins": ["loopback", "https://tools.example"]`. A venue reached by another name, such as a tunnel's or one in the hosts file, answers 421 until the name is its `baseUrl` or `hostname` or is in `allowedHosts`. `"*"` in either setting restores what it did before (#739).
- An agent's `llmTimeoutMs` counts how long the model has been silent, not the whole call, and defaults to 5 minutes instead of 2. A model operation called without an agent has no time limit (#651).
- **Breaking:** an agent's or session's `accepts: "owner"` means the owner alone: the owner's other agents, callables and holders of a grant are refused, where before it was the same as stating none. Only the owner in person, their own access tokens included, replaces or clears it, on the agent, in a session or on a fork. An agent that states no `accepts` is unchanged (`venue/docs/RULES.md`).
- `job:message` to an agent's job asks the rules on `agent/message` for that agent, as a message to the agent does.
- **Breaking:** a human request that names no `timeout` expires after 7 days instead of never; `adapters.hitl.defaultTimeoutSecs` sets another default, or `null` for none.
- Venues with `adapters.p2p.join: true` now forward signed Convex point messages by default. Set `adapters.p2p.relay: false` to opt out.
- **Breaking for embedders:** the venue's sign-in, rate-limit and browser-origin policy applies to WebSocket routes as it does to HTTP ones. A browser page may open one only from an origin in `corsOrigins` or the configured `baseUrl`.
- Cancelling a request or chat stops the agent's turn that is answering it, and stopping a turn ends its model call and the operations its tool calls run (#778, #782).
- `scheduler:schedule` refuses an operation that does not resolve, and a tracked fire that cannot start leaves a failed job saying why (#639).
- An A2A task whose result has text in `output` returns it as a text part, followed by the data part with the whole result.
- A holder of `outbound` may open WebSockets as well as make HTTP requests.
- A venue's start writes its adapters' assets and catalog in one transaction, so a start that fails writes none of them. An adapter that fails to install, or whose writes fail, is failed with none of its assets in the asset listing, and the venue starts without it.
- The `file` adapter has no default `tmp` root: a venue gets a temporary directory only for a configured `{"temp": true}` root, and that directory is deleted when the root is removed or the adapter closes, rather than at JVM exit.
- **Breaking:** an agent session belongs to who started it. A caller that names a session (`sessionId`, A2A `contextId`) must act for one of its `parties`, the agent's owner or controller, or the agent itself, as admission means acting for, or be admitted by the session's own `accepts`; any other admitted caller gets `agent:unknown-session`, as for a session that does not exist (#741). A channel binding's conversation still takes every sender it admits.
- An agent's `[From …]` hint names each principal as the agent would refer to it (your owner, you, sibling agent `g/<id>`, user `<did>`, agent `<ownerDID>/g/<id>`, an anonymous caller, the venue) and access tokens and callables by their paths; it no longer says "venue-verified" or "not your owner", and the standard templates explain the new wording.
- A request the venue's own code makes for a principal reads as that principal directly rather than as a sign-in.
- The owner's messages carry the `[From …]` hint only when where they come from changes, so a conversation over one HTTP login or access token is labelled once; every other source is still labelled on every message.
- **Breaking:** a model call is sent to its provider once and fails; it used to be sent up to three times (#781).
- **Breaking:** a model provider that cannot be reached, drops the connection, rate-limits or fails no longer suspends the agent: only the task or chat being worked on fails, and its caller decides whether to retry.
- Refusals of an unknown setting or input field in the Convex, P2P, preferences, Python, Discord, Slack and WhatsApp adapters name the one most likely meant, when one is close.
- `skill_load` accepts both `name` and `ref` when they resolve to the same skill, and returns a corrective hint when they conflict (#786).
- Repeating `skill_load` on an already-loaded, unchanged skill returns a short notice instead of re-appending the skill body (#760).
- Model operations (`v/ops/langchain/*`) fail the job with a typed error on setup, input, key-grant, or SSRF refusals instead of completing with `{status: "FAILED"}` (#780).
- An agent calling a tool name it cannot call gets one hint: the skill to load when an advertised skill binds that name, otherwise the callable tool it most likely misspelt, typing slips now included as well as case and separators.
- Deleting a job that has not finished (`PUT /jobs/{id}/delete`) cancels it first, with the reason "Job deleted": its work stops, its waiters and SSE stream see the cancellation, and then the record is removed. It used to remove the record and leave the work running.
- Job records no longer carry what the venue kept on them only to carry a job on after a restart, and older records lose it too (venue version 5): `mirrorOf` on the job a caller is given when it stops waiting on a tool call, `remoteAgent` on a `remoteagent` job, and `project` and `kind` on a Claude Code job. A Claude Code job's `session` stays, and its project is in its `input`.
- A job's scratch (`t/`) lasts until the job finishes and is not part of its record: a read of a job shows no `temp`, a finished job or task has no scratch to read, and a `t/` write no longer changes the job's `updated`. Older records lose `temp` too (venue version 5), and only an unfinished job's scratch is kept.
- **Breaking:** `agent:create`, `agent:from-skills` and `agent:fork` refuse a new agent id with anything but the letters `a-z` and `A-Z`, digits, `.`, `-` and `_`; agents with other ids keep working (#810).
- **Breaking:** `covia:list` leaves out a `fields` value over 1,000 bytes, as `truncated` with its size, unless `maxSize`, now in its input schema, is raised; `GET /values/list` still allows 1 MB (#776).
- `agent:request` refuses an `outputPath` in the request's own scratch (a `t/` path on a request made outside any job or task), where the result would go as the request ended.
- Requires Convex 0.8.21. Rebuild adapter modules with the venue.
- Logback 1.6.10.
- The document of a `did:web` identity must arrive whole within 5 seconds and be at most 64 KiB; its first 32 signing keys count.
- **Breaking:** `http:*` fails on a response body over 32 MiB unless `adapters.http.maxResponseBytes` allows more.
- `p2p/peers` lists at most 200 nodes, with the number known in `total`, and leaves out names and addresses that aren't plain text.

### Fixed

- P2P nodes answer peer requests from a separate public store, keeping private node records out of lookups by hash.
- Cancelling a queued Convex peer start or stop prevents the change. Start works again after an unexpected peer shutdown.
- Concurrent `convex:transact` calls with the same peer, signer, address and timeout share sequence allocation.
- Cancelling a Convex job while it connects prevents submission. Transactions already sent may still take effect.
- Pending secret writes cannot follow a deleted account into its replacement.
- Reusing a token name no longer lets an in-flight request update, revoke or record use of the replacement.
- Embedded notification reads now require inbox read permission as well as access to the source.
- Deleting an account prevents pending writes from restoring its callables, rules, access tokens or keyring entries.
- Deleting an agent removes bots it created. Stopped bots cannot act as a replacement or as their owner.
- Deleted Telegram bots and their conversations stay deleted when cleanup of an old workspace fails.
- Webhook receipt pruning publishes one change per batch.
- Setting `etch.cipher` for a venue whose store was created without encryption logs a warning at each start, and `stateEncrypted` in `venue:show-config` says whether the store really is encrypted. A store keeps the encryption it was created with, but the report repeated the setting.
- An admin operation refused because a capability's gate did not pass says so, with the gate's reason.
- An MCP server or tool given `auth: "oauth/<provider>"` is refused. The text itself was sent to the server as the token.
- `connections:status` allows `oauth` as a credential's `source` in its output schema, as it answers for a connected account.
- A call to a tool on a remote MCP server is no longer cut off after 10 seconds: it waits for as long as the tool runs, and an agent that made it carries on after its `toolCallTimeoutMs` and is given the outcome later, as with any tool.
- A call to a remote MCP server that has restarted since the venue last used it fails saying the server no longer holds the session, and whether a tool call may have run, instead of as an unexplained failure of the venue.
- `mcp.toolCallTimeout`, `anonymousToolCallTimeout`, `keepAliveInterval` and `maxConcurrentToolCalls` are no longer reported as unknown configuration fields, which `strictConfig` refused to start with.
- A2A `SendMessage`, `SendStreamingMessage` and `GetTask` honour `historyLength` (#949).
- `http`, `mcp` and `a2a` operations refuse a `bearerSecret` that is not text, instead of sending the request without a credential (#906).
- An agent on Mistral can load a skill, and go on from context the venue loaded or tool calls another model made.
- A tool call whose arguments give a key twice in one object goes back to the model to correct. The last value won and the others were lost.
- Several thinking blocks in one Claude reply go back to Claude as they came. They were joined into one, which Anthropic refuses (#826).
- A store from 0.11 or earlier holding an empty session id now upgrades.
- A venue that fails to start closes its store, whatever its clean-up meets, so the same process can open it again.
- `VenueServer.launchAsync`, and `launch` called from a virtual thread, no longer hang on Java 21 to 23 with few processors.
- A venue whose port is taken refuses to start before it upgrades its store or resumes any work.
- MCP servers in the config are contacted together at startup, so several that do not answer cost one wait rather than one each.
- A failed request to a remote MCP server no longer breaks other callers' requests to it that are still running.
- `grid:run` and `remoteagent` calls to another venue fail when this venue refuses to send them, such as to a caller without `outbound/http/post`, or the target answers only HTTP 429; the job stayed `STARTED`.
- A download or other response that fails after it has started is cut off, so its caller sees that it is not whole; it ended as a normal 200, sometimes with the error's text in it (#963).
- MCP and A2A clients inside a web page can use a venue: CORS allows the headers their specifications have them send, and exposes `WWW-Authenticate`.
- A rejected `user:create` with a conflicting authentication key leaves no partial account.
- Deleting a session or settling a parked task preserves the next wake for the agent's remaining work.
- An agent's parked task comes back when due, even after its wake event is triggered early or a session's wake that a transition asked for has come. It waited until the venue restarted.
- A restart immediately after an agent cycle preserves the wake requested by its transition.
- An in-flight user transaction cannot write to a replacement account with the same DID.
- A store failure during publication leaves a committed multi-venue change visible at every participating venue.
- `dlfs:read`, `vault:read` and `file:read` answer a binary file in the caller's own drive with a content `ref` that works, instead of a WebDAV `url` that did not open it. The `url` is still given to the venue's public identity where WebDAV is on.
- A refusal from OpenAI fails the call with `model:declined`. It was an empty reply.
- An unexpected failure while the venue starts scheduled events no longer loses events that are due or stops the scheduler until the next event is added.
- A failure of the venue's store during an agent's turn fails that turn's work and leaves the agent running, rather than suspending it.
- A failure of the venue's store while a venue starts no longer leaves an adapter off until it is restarted.
- A scheduled event that an embedder's own transaction cancels as it comes due stays cancelled. A recurring one could come back.
- A Claude 5 model the catalogue doesn't list runs with its family's options.
- `langchain:models` reports a provider `ready` to an agent when the agent's own model calls find its key.
- Calls to MCP servers, A2A agents, HTTP services, model providers, chat platforms and other venues no longer stall while other code in the process keeps Java's shared thread pool busy. On Java 25 with one or two processors, a single blocked task was enough.
- More operations declare their secret fields, which their job records then show as `HIDDEN`: the token `crypto:jwt-sign` returns, and the signature `crypto:jwt-decode` does; `values` in `kubernetes:secret` and `manifest` in `kubernetes:apply`. A caller that starts `crypto:jwt-sign` as a job and reads the job (`POST /api/v1/invoke`, or `grid:run` with another venue) gets `HIDDEN` in place of the token: use `POST /api/v1/run`, which returns the result directly.
- Where an operation takes a reference to a secret (`bearerSecret`, `secretHeaders`, A2A `auth.secret`, `auth` in `mcp:add-server` and `mcp:add-tool`, the `seed` and `mnemonic` of `crypto` operations, `seed` in `convex:sign` and `user:import`, the credentials of a new Discord, Slack, Telegram or WhatsApp bot), its job record keeps a reference and shows anything else as `HIDDEN`, and an error quotes only a reference. An operation declares such fields in `secretRefs`.
- Job records of `http:get`, `http:post` and `websocket:connect` show headers whose names suggest a credential, such as `Authorization` or `Set-Cookie`, as `HIDDEN`. A caller given the result directly (`POST /api/v1/run`, a tool call that finishes within its time limit) still receives the real response; one that reads the job does not.
- `http` operations refuse a header that cannot be sent, such as one with a line break in its value, as invalid input naming the header.
- A stored secret that no HTTP header can hold, such as one with a line break in it, is refused by its name (`s/NAME`) before `http`, `websocket`, `mcp`, `a2a`, messaging, speech or SonnyLabs operations send it.
- The job record of an `agent:request` always names the agent, session and access token, however soon the agent answers.
- Cancelling `p2p:connect` before it connects stops the venue dialling the peer.
- A `p2p:connect` that fails stops the venue dialling the peer, and says why it failed.
- The DEBUG log no longer holds the text of messages, replies, tool calls or tool results: it shows roles, sizes and tool names (#863).
- The venue closes its connections to a remote MCP server after five unused minutes, and when the server is removed or refreshed (#770).
- A structured `agent:request` to an imported A2A agent sends its `task` as text, with the whole input as data when it has other fields: an agent that reads only text got no instructions.
- `a2a:import-agent` takes the agent's JSON-RPC interface wherever its card lists it, and refuses an agent that has none. It took the first interface, whatever its protocol.
- **Breaking:** `a2a:import-agent` with `auth` takes an endpoint on another origin than the address given only if `auth.origin` names it, and an import from an `https` address refuses an `http` endpoint.
- A chat with or request to an imported A2A agent fails when the agent can't be reached, breaks off or answers with a server error, and `errorCode` says whether it may have the message: `a2a:not-sent` or `a2a:no-response`. The job stayed open for good. The same goes for a `remoteagent` agent, with `remoteagent:no-response`.
- `a2a:send` fails with `a2a:not-sent` when it can't connect to the agent, instead of leaving its job open.
- `job:message` refuses a job of a native agent, which takes messages through `agent:message`. It reported success and dropped the message.
- **Breaking:** a question from an imported A2A agent ends the `agent:chat` it answers, as its `response`, and the session's next turn continues the same task. The chat stayed open without showing the question, and only `agent:message` answered it. An `agent:request` stays open with the question as its progress.
- Outbound A2A requests send `A2A-Version: 1.0`, as A2A 1.0 requires.
- An A2A agent that can't be reached, or whose Agent Card is missing or malformed, is reported in plain words (#630).
- A venue on Java 21 to 23 could stop for good under load, while it recorded work delegated to another venue, or received a webhook or a message from a chat platform.
- DeepSeek and Gemini get back the reasoning and tool-call signatures they require, so their agents can go on after a tool call (#826).
- A Mistral model with reasoning on can be used: its reply is read, and its thinking goes back to it unchanged (#826).
- The DEBUG log no longer shows the thinking sent back to a model provider (#826).
- An act that needs the user in person refuses a call into the user's callable that an agent or another principal's callable made, through however many callables.
- The skills index and `skills:list` name a skillset's member by its key, the name `skill_load` looks up; a different `name` in its metadata was shown before, and could not be loaded (#806).
- A model is told a tool parameter's limits, default and other keywords its provider's tool format has no place for: they are added to the parameter's description (#799).
- An agent whose config names neither a model operation nor a `systemPrompt` runs on the venue's `defaultLlmOperation`, not always the built-in one.
- An agent that another agent creates runs on its creator's model when its config names none, and follows it when it changes.
- A crash or power cut during start-up store collection (`etch.gc.onStart`) no longer leaves a store that can't be opened (#614).
- An agent no longer runs once more, with nothing to do, when a wake comes after its last run has already taken the work.
- A tool call whose arguments are not a JSON object always comes back to the model as an error it can correct, and no longer makes the provider refuse the rest of the conversation. The log no longer quotes the arguments.
- An `invoke_tool` call the model wraps once too often (`{input: {name, input}}`) runs as the call it holds instead of being refused.
- A chat message that reached a message relay just as a device's poll ended is kept for the next poll instead of being lost.
- An A2A task that fails, is rejected or is cancelled says why in its status message, and a job mirroring a failed remote task gives the remote's reason (#630).
- `grid:run`, `grid:jobResult`, `job:result` and remote agent calls fail with the `errorCode` and `info` of the job they ran or waited for, not only its `error`.
- A message or tool result a model provider declines no longer blocks its session: the call fails with `errorCode: "model:declined"` and `info: {provider, model, category}`, and later calls carry a notice in its place (#805).
- Joining the P2P network publishes the venue's signed identity immediately, even when no further updates follow.
- A client keeps a venue's DID for an address only when the address proves it (a did:web DID at its own address), so a different venue later answering there, such as a local venue restarted with a new key, is seen by the next connection instead of being refused or sent credentials for the old one (#777).
- The MCP Java SDK is 2.2.1, which brings Reactor Core 3.9.0 in place of 3.7.0 and its advisories CVE-2026-47857 and CVE-2026-47863 (#859).
- Jackson is 2.23.1 and 3.1.10, clear of its published advisories, CVE-2026-142547, CVE-2026-142548 and CVE-2026-150521 among them, and a project that depends on the venue gets the same versions.
- Discord bots accept their token secret bare or as `Bot <token>`, the form the Discord connection skill needs, so one `DISCORD_BOT_TOKEN` stored as `Bot <token>` serves both; a prefixed token was sent as `Bot Bot <token>`.
- A stored model key with a byte-order mark or surrounding whitespace now works, and a key that cannot be sent fails once as a configuration error instead of being retried.
- `skill_load` or `context_load` of a key declared when the session was created leaves the declared entry in place, answering that it is pinned, so `context_unload` can no longer remove it afterwards.
- A goaltree subgoal is given the skills and data its parent loaded during the conversation; it was told they were loaded without being shown them.
- `skill_load` no longer sends a skill's text a second time when the agent's config already loads it, when the load names a new `budget` or `volatile: false`, or after compaction has put an edited skill back; and it loads an edited skill again whichever address names it, or when only the content its `content.ref` names has changed.
- `user:list` (and `GET /users`) no longer fails as a whole when a user is deleted while it runs, and `user:info` on a user deleted during the call answers not found (#756).
- `PUT /jobs/{id}/pause` and `/resume` answer 503, not 400, while the job's adapter is not running, as message delivery does.
- `job:result` on a job recorded as unfinished but not running on the venue is refused as not active instead of waiting for ever.
- A remote job (`grid:run`, an A2A send, a remote agent call) cancelled just as the other venue accepted it, while this venue was shutting down, is cancelled there too; the cancellation could be recorded as `unknown` and never sent.
- The Jira connection skill takes the user's Atlassian site from `w/connections/jira` in their workspace, and searches at Jira's current address. `connections:status` answers the site to call as `site.baseUrl` once it has checked it is an address of the service, and Jira counts as configured only with both a site and a credential.
- Creating a drive or an agent for another user follows `users.autoCreate`: an owner with no account at the venue is registered only where it is on.
- **Breaking:** through an access token or a callable, another user's data that a presented grant or the public scope opens is reached only where the token's or callable's caps cover it too, for every operation.
- The skill-authoring, skill-import, http, auth and adapters skills no longer give outdated advice on child skills, live index lines, identity across venues, identity token lifetime and disabled adapters.
- An endpoint the operator configured at a private address passes the address policy however its port is written (`https://10.0.0.1:443`).
- A skill the agent's config offers, such as the user's own in `w/skills`, is no longer replaced by one of the same name that a loaded skill names in `skill.skills` (#993).

## [0.12.1] - 2026-11-23

### Added

- Claude models through OpenRouter (`anthropic/…` ids) are prompt-cached with OpenRouter's automatic caching, honouring `cache` and `modelOptions.cacheTtl` (#648).

### Fixed

- `skill_load` reports only what a load newly makes discoverable: `revealed` no longer repeats skills an earlier load revealed, and `skillIndex` holds just their index lines instead of every discoverable skill, and is left out when nothing is new.
- A system message that ends an agent's Anthropic call, such as a loaded skill's body, is written to the prompt cache when it is first sent instead of being sent uncached and written on the next call (#726).
- `skill_load` results no longer repeat the loaded skill's `skills` and `skillsets` refs; `revealed` and `skillIndex` say what they made loadable.
- A forced `agent:trigger` always gets a cycle that begins after it: one that arrived as a run was ending ran no cycle, and one that arrived during a cycle was absorbed by it. The trigger records a wake on the agent, and its `wait` covers that cycle; an agent's trigger of itself from its own cycle still asks for none.

## [0.12.0] - 2026-11-20

### Added

- Compaction keeps the messages and answers of an agent's last exchanges after its summary, their tool calls and results staying in history: the agent's `compactKeep` sets how many (default 5, 0 for none), `agent:compactSession` takes `keep` to override it and reports `keptExchanges`, and a conversation of no more exchanges than are kept is left unchanged.
- Asset creation consistently accepts `asset/store` on the owner's `a/` collection across adapters and REST registration; existing unscoped grants remain valid.
- Outbound HTTP requests require method- and destination-scoped `outbound/http` authority; configured agent models use harness authority, and the address-policy bypass is now `admin/outbound/bypass`. An endpoint the operator configured, such as the venue's Ollama URL or a messaging adapter's `apiUrl`, still passes the address policy without `http.allowedHosts`.
- Agent operations' `agentId` accepts an agent's DID (`<ownerDID>:g:<id>`), the values API's `agent` selector accepts `g/<id>` and `<ownerDID>/g/<id>`, and a messaging binding's `agent` accepts all of these forms, each checked for access as the existing forms are; a binding whose `agent` names no agent is refused when it is created.
- Job-specific `job/read`, `job/manage` and `job/message` grants replace CRUD permissions on Job APIs; lifecycle controls return acknowledgements.
- Embedded simulations can discover the next queued scheduled timestamp across venues and advance directly to it (#683).
- DLFS entries carry application metadata: `dlfs:setMetadata`, `file:setMetadata` and `vault:setMetadata` set or clear it (`crud/write`), and `dlfs:stat` and `file:stat` return it; a move keeps it, replacing a file's content in place keeps it, and deleting the entry removes it (#659).
- Universal Job tools (`job:status`, `result`, `cancel`, `pause`, `resume`, `message`) manage local and remote work independently of its execution adapter; agent skills use them and existing Grid Job tools remain compatible.
- Access tokens: any user or agent can create a scoped bearer that acts with its issuer's authority within the token's caps and is accepted only at the access points it names; the `token` adapter keeps them (`token:create`, `update`, `delete`, `list`, `get`, needing `admin/token/<access point>` on `x/token/<name>`), and `adapters.token.keepRawTokens` keeps bearers to read again; a user sees its tokens, never their bearers, at `x/token`.
- An agent is told where each message or task started and who handed it on: the sign-in, access token, messaging bot or scheduler it started at, then each callable or `admin/sudo` that handed it to another principal, in a `From (venue-verified)` hint on every attributed incoming message except the owner chatting directly, which carries one only when it follows another source; older turns keep their label wording, and an unreadable route never reads as the owner; an approval request records the same route, and work resumed after a pause or a restart keeps it (#709).
- Every recorded job keeps the state it runs in from admission, and a scheduled event the same, so work carried on after a restart acts with exactly the narrowing and grants of the request that started it, whatever its operation.
- The standard agent templates tell an agent how to read the `From` element: only its owner's messages carry its owner's instructions, and anyone else's are requests; agents created before keep the instructions they were created with.
- New agent turns no longer show a bot message's `authentication` record in `agent:history` or the agent timeline; the `From` line still names the bot, sender and chat.
- MCP tokens: access tokens accepted at the venue's `/mcp` alone, offering chosen operations as tools, made and managed with `mcp/token` (`mcp:create-token`, `update-token`, `delete-token`, `list-tokens`, `get-token`); emptying its caps, deleting it or its expiry revokes one.
- Callables: a user, agent or the venue publishes an operation for others to call, run as the publisher within fixed caps in the publisher's namespace, so the jobs and events a call starts are the publisher's (`callable:create`, `update`, `delete`, `list`, `call`, needing `callable/manage`); callers hold `callable/call` or pass a gate operation the publisher chooses, such as `v/ops/callable/gates/anyone` or `gates/callers`; a call may call callables; a user sees its callables at `x/callable`.
- A callable is invoked as an operation by its path, `<ownerDID>/x/callable/<name>` or `x/callable/<name>` for one's own, wherever an operation is named, such as `/invoke`, `grid:run`, orchestration steps and agent and MCP token tools: it takes the target's input and schema, invoking it needs `invoke` on the path, and a caller the callable does not admit is told the operation does not resolve.
- Caps given to an access token or callable lie within what the request giving them may do itself, so a token's request or a call creates tokens and callables within its own caps, which keep them once it is gone; changing or reading one again needs authority covering its caps, and only an unrestricted token or call creates or forks an agent.
- `adapters.convex.timeoutMillis` sets how long `convex:query` and `convex:transact` wait for the peer's result; the default is the Convex client's own, 20 seconds.
- `venue:adapter/restart` stops an enabled adapter, offers it its configuration again and starts it; `venue:adapters` lists each adapter's `status` and a failed adapter's `reason`.
- A configured Python function whose settings add `principals: true` is also passed its frame's `authority` and `caller`, so one offered through a callable can keep each caller's state apart (#706).
- The model option `emptyResponse` says how a response with no text and no tool calls is read: `stop`, a silent reply and the default; `content_filter`, the provider declined; or `error`, no answer. The last two fail the call.
- A venue with a public hostname takes its users in short form wherever a principal or a path is given, in operations, REST routes and configuration (a messaging bot's or Claude Code project's `user`, the `secrets` bootstrap's keys): `u:bob` for `did:web:<hostname>:u:bob`, `u:bob:g:helper` for his agent and `u:bob/w/notes` for his path; records hold the full DID.
- Job ids are documented as time-ordered: each starts with its job's creation time in milliseconds, so a listing of an account's `j/` can seek to the jobs created since a given time (#700).

### Changed

- An agent takes tasks only when its config sets `acceptTasks: true`, as every template except `minimal` does, the messaging modules' included; without it `agent:request` is refused and the agent's context carries no task tools or no-task notice. An agent created before this release does not set it, so it refuses requests, scheduled ones included, until `agent:update` sets it; the tasks it already holds still run.
- A running venue whose record another writer with its key changed while the venue changed it too writes its own version over the other, logs the fork at ERROR naming both versions, and stops: a standalone venue process exits with status 70. Find the other writer, such as a second instance or state delivered from outside, before restarting it.
- HTTP, MCP and A2A agent input shows transport and protocol hints, including signed owner logins; credential classes stay in structured provenance only, and sibling-agent labels and standard templates distinguish shared ownership and token issuance from owner approval.
- Capability documentation now inventories module abilities, resource scopes and model-call boundaries; UCAN issuance cannot use presented granting rights to escape access-token or callable caps.
- A stored secret or connected account that fails its integrity check, because it was altered or damaged or the venue key is misconfigured, is the venue's own failure: REST answers it as a server failure, A2A as `INTERNAL`, an agent whose step it stops is suspended, and the venue logs it once at ERROR naming whose it is; the message still names the record and how to replace it (#668).
- Answering an approval request, `secret:extract`, `user:export`, `user:clone` from one's own account and reading or changing one's own sign-in keys need the user in person: work a job or scheduled event carries on later, and an operation a bot runs, can no longer do them.
- A live dictation belongs to the principal that opened it: its access tokens feed it, its agents and other users do not. The messaging adapters' `bots` lists each bot the request may manage (`<adapter>/manage` on `<owner>/<adapter>/<name>`), so an agent sees its owner's bots only when its caps allow managing them.
- Running Python is the operator's: each configured function needs `admin/execute/python` on `<venue DID>/python/operations/<id>`, which the venue holds and can grant to a user.
- An adapter that fails to start, at launch, enable or restart, including one that refuses a setting in its `adapters.<name>` block or fails to install, no longer stops the venue: it stays enabled but failed and is treated as stopped, its operations refused as not running, until restarted.
- A disabled adapter is offered its settings and installed at launch, so it recovers its own unfinished jobs: an agent's queued requests survive a launch with the agent adapter disabled, and enabling the agent adapter wakes agents with queued work. At shutdown a stopped adapter's jobs go to that adapter; pause and resume are refused for its jobs, as messages are.
- Configuring and installing an adapter start nothing: Python scripts load, speech models are fetched on a settings change, and Claude Code's idle-session reaper runs only once the adapter has started, so a disabled adapter does none of these.
- A `venue:adapter/configure` change the adapter refuses with an error is reverted to its previous configuration.
- A scheduled fire's job is recorded in the same commit as its claim, and a remote agent turn's backend job with the turn's link to it, so a restart never leaves a failed job for a fire that then runs again, nor a backend job its turn has no record of.
- A P2P node that cannot launch, such as on a port in use, is unavailable rather than a configuration error.
- `admin/sudo` (`user:sudo`) is a call into the user: the nested operation runs with the user's whole authority, what it does and makes, such as jobs, events and agents, is the user's, and the delegate's grants no longer bound it. Entering is checked once, whatever request makes it.
- `user:sudo` refuses the venue's own DID and its public principal as targets.
- Minting a user's identity token (`auth:identity-token`) needs the user in person, so neither a delegate under `admin/sudo` nor work carried on later can.
- Making, rotating or reading the bearer of an access token a user issues needs the user in person, since a request through it is the user in person: a delegate under `admin/sudo`, a callable's call and work carried on later cannot.
- An agent's `accepts` (`"venue"` included) and the `callers` gate admit what acts for a principal they name, such as `accepts: [bob]` admitting Bob's agents, and every admission and gate reaches a caller only as far as its agents' caps and its tokens' and callable's caps cover the act, so a capped agent loses what `"anyone"` and `gates/anyone` gave it beyond its caps.
- A request through an access token makes an agent act (`llmagent:chat` or `goaltree:chat` invoked directly) only when the token is unrestricted, whether the token's issuer is the agent's owner or the agent itself, and the step stays narrowed by the token, so revoking it stops the step.
- `auth:whoami` adds `origin`, the principal the request authenticated as, where that is not its caller, such as a delegate under `admin/sudo`, and audit events add `origin` for the same.
- An agent whose controller is in another account is the principal its acts name: a callable it calls records it as the caller and a dictation it opens is its own, and work it leaves acts with its controller as it stands, not the one it started with. One whose controllers lead back to it through another account acts with no authority.
- A scheduled event is a capability resource, `<account>/x/schedule/<id>`: `crud/read` lists it and the new `schedule/manage` cancels or triggers it, so a capped agent or token needs these caps even for the events it scheduled; `scheduler:list` adds each event's `id`.
- A job, approval request and scheduled event name one `caller`, the principal that called, and no `owner` (COG-8): a job or request leaves out a caller that is the account keeping it, which listings, lattice reads, copies, exports and clones carry as stored, while `POST /invoke`, `GET /jobs/{id}` and its SSE updates, `job:status` and `hitl:list` name it in full; `scheduler:list` no longer gives `owner`. Venue version 4 converts stored records and ends work an `admin/sudo` delegate left before `admin/sudo` acted as the user: unfinished jobs fail saying why, open approval requests are cancelled and scheduled events are removed, while finished records keep naming the delegate.
- An agent's harness runs in its controller's frame: what it starts, such as its model calls and an external agent's backend job, records the controller as its caller in the controller's account, and names in the agent's configuration resolve in the controller's namespace; the agent's tool calls still run as the agent.
- Adapters refuse settings with a configuration error, from the venue config and from `venue:adapter/configure` alike; anything else an adapter's `configure` throws, a module adapter's `IllegalArgumentException` included, is reported as that adapter's fault rather than as invalid input or the `venue` adapter's.
- A module's adapters take their settings from `adapters.<name>` like any other adapter: `modules` entries and `venue:module/load` no longer take `config`, so the Python module's settings move to `adapters.python`, which `adapters.python.enabled: false` switches off. Python without a usable CPython fails to start, so it is left failed with the reason, and its settings cannot change until the venue restarts.
- MCP bearer retrieval uses `admin/token/mcp`; `admin/token` remains its parent for administration across token kinds.
- Job, task and session ids are Blobs in agent records, job records, HITL requests, operation results, live events and messaging bots' conversations and receipts, so JSON shows them as `0x…` where results, events and HITL records gave bare hex, and error messages and the text an agent's model is shown write them as `0x…` too; inputs take either form, and an A2A `contextId` stays bare hex. Venue version 3 and messaging adapter state version 2 convert stored records, and user exports are version 3, which an older venue refuses.
- Venue administration requires `admin/user/*`, `admin/adapter/*`, `admin/venue/*` and `admin/sudo` capabilities; the former user, adapter and venue abilities are no longer accepted for these actions. Listing adapters needs `admin/adapter/read` and changing them `admin/adapter/manage`; adding another user's sign-in key needs `admin/user/authentication-add` and revoking one `admin/user/authentication-revoke`; `admin/venue/compact` is reserved for compacting the store (#704).
- Remote submissions and direct Job controls use explicitly selected remote credentials; local proxy cancellation controls only its bound execution.
- Grid and Job tool descriptions distinguish submission, observation and compatibility entry points, with clearer handle, status and cancellation guidance and leaner workflow skills.
- Automated venue deployments use the tested build's image digest; manual redeploys select a successful image-publishing run.
- LangChain4j 1.23.0, A2A 1.5.1.Final, Nimbus OAuth/OIDC SDK 11.39, CommonMark 0.32.0; the Documents module uses Apache POI 6.0.0.
- Requires Convex 0.8.20. Rebuild adapter modules with the venue.
- A convex-db statement that fails while running, such as a failed cast, is refused with its SQLState, as other databases' statements are.
- Disabling a messaging adapter (Telegram, Discord, Slack, WhatsApp) stops its bots at once, closing their polls and connections, and enabling it starts them again; a replaced one's bots stop before its replacement's start.
- The `:latest` Docker image and the `latest-snapshot` release follow the `qa` branch, published only after the integration tests pass, rather than every push to `develop`.
- A messaging bot an agent created uses its credentials and runs its relay's `admit` and `charge` hooks with that agent's authority, not its user's: an agent with caps needs `secret/use` on each secret the bot names, and its caps must cover what the hooks do.
- `mcp:tools-call` and `mcp:tools-list` hide `token` in their job records, both the bearer in the input and a top-level `token` in a tool's result; a caller waiting for the result still receives it.
- `mcp:tools-call` and `mcp:tools-list` take `bearerSecret`, a secret holding the bearer, as an alternative to `token`.
- A model reply's `finishReason` uses OpenTelemetry's GenAI values (`stop`, `length`, `tool_call`, where `tool_execution` was), and `providerFinishReason` gives the provider's own value.

### Removed

- A gate's input no longer carries `owner`: a capability gate or callable gate is told `{operation, input, caller}`.
- Python instances (`python:instances/create`, `list`, `call`, `close` and `adapters.python.instances`): configure each function under `operations` and offer it to others through a callable; a config naming `instances` is refused (#706).
- Maven Central no longer receives `covia-python`, `covia-python-adapter`, `covia-whatsapp`, `covia-slack`, `covia-sonnylabs` or `covia-documents`; their module jars stay on GitHub Releases (#681).
- The per-user job cap: a user may have any number of jobs, `rateLimit.maxConcurrentJobsPerUser` is ignored with a warning at startup, and `venue:showConfig` no longer reports it (#710).

### Fixed

- An agent on a Claude model whose `nativeSystemMessages` is on keeps running after it compacts: context it pins again after its summary, with no turn of the caller's to follow, reaches Anthropic as a `[system: …]` user message in place, instead of the venue refusing the call before it is sent.
- An agent that triggers itself while it runs, by `agent:trigger` or by `scheduler:trigger` of a request to itself, gets its answer at once instead of being held until its tool-call limit; `scheduler:trigger` of a request returns its task once the request's own `timeout` passes (#714).
- `agent:request` without `input` is refused when it is made, naming the field, instead of queuing a task with no instructions for the agent to fail.
- The `agents` skill offers `agent:suspend`, `agent:resume` and `agent:delete`, which its guidance tells an agent to use (#707).
- Venue and user DID documents name the context that defines their `Multikey` keys, and the venue's API service has an `id` (#657).
- A turn sent to an external agent, such as one on Claude Code, records its caller and route in the agent's session, as a native agent's does (#713).
- A capped agent behind a Telegram, WhatsApp or Slack bot receives media without a grant on the media drive: the bot stores what arrives itself, writing only that drive (#682).
- `agent:context` for a goal-tree agent includes the notice that its turn is answered by its final message, as the live call does.
- An agent on an Anthropic model with native system messages answers the next turn after a reply with no text, instead of failing because the provider rejects the request's message order.
- A model provider's refusal, content filter or `error` fails the model call with a reason naming the provider and its own value, instead of returning an empty or partial reply: the task or chat the agent was answering fails with that reason, which the Telegram and Discord bots show, and the agent carries on.
- A response with no choices from OpenAI or a provider reached through its API (Gemini, xAI, DeepSeek, Mistral, OpenRouter) fails the model call as no answer, so the agent's task or chat fails and the agent carries on, instead of the agent being suspended as if the provider were down.
- Updating an agent's config, even a field its prompt does not read such as a sampling field set to null, no longer moves skills its sessions have loaded into the start of their prompt, which stopped the provider's prompt cache applying.
- Agent conversations retain runtime guidance before replayed thinking, and Anthropic continuation state survives final answers and empty signed replies.
- Per-agent A2A task lookups stay in the asker's account, including live public tasks and requests with an `owner` hint.
- An unanswered human ask made outside a task no longer faults the agent when it settles an unrelated task.
- A DLFS file written by `create`, `write`, a content upload or `archive` changes in one update once all its content has arrived, so a write cut off part-way leaves the drive as it was; a write onto a directory fails as a conflict (#629).
- `archive:list` and `archive:extract` read a zip stored in a DLFS drive instead of failing as a venue fault.
- `archive:extract` checks each file it writes against its root as `file:write` does, following links.
- A write to a symbolic link in a host root fails as bad input rather than as a venue fault.
- Equivalent agent sessions reuse the same instruction prefix: internal owner identifiers are omitted from model-facing attribution, and the session handle stays available outside the cached head (#715).
- LLM tools preserve capability-array unions and arbitrary JSON values instead of advertising them as objects, enabling agents to create scoped MCP tokens.
- Generic MCP tool calls declare their required tool name and arguments for agent discovery.
- MCP token schemas describe each capability's resource and single ability, including optional caveats.
- Account REST reads and deletion honour delegated administration grants in `X-Covia-Ucans`.
- Job SSE subscriptions no longer miss completion while connecting or deliver initial state after a newer update.
- An embedded venue on a persistent store closes itself on JVM shutdown, and the shutdown waits for a close already under way, so Etch no longer closes the store beneath the venue's final save (#699).
- Grid operations honour explicit remote result wait timeouts, submit asynchronously without background polling, and reject non-string venue targets instead of executing locally.
- `user:delete` no longer leaves cleanup pending for an adapter registered while it runs.
- Fetching one speech model file, voice or library pack twice at once no longer fails one of the fetches (#647).
- Stopping or reconfiguring a Telegram bot just as it polls no longer leaves that poll running for up to 30 seconds or holds up the change for 5.
- Deleting, reconfiguring or disabling a Telegram or Discord bot that is still connecting no longer waits for the connection (for Discord, without limit), and one bot's slow connection attempt no longer holds up the others' retries.
- Deleting, reconfiguring or disabling a Telegram bot no longer waits up to 5 seconds while it handles an update it has received or waits to retry a failed poll.
- A secret longer than about 4 KB stays readable once the venue has saved it to its store, instead of being reported as damaged moments after it was set.
- Using a connected account the venue cannot read is refused with a reason (connect it again with `oauth:connect`) instead of failing as an internal error, and `oauth:disconnect` removes one instead of failing.
- `convex:query` and `convex:transact` accept a source of `nil` instead of refusing it as empty.
- A `convex:query` or `convex:transact` source that is empty or not one Convex Lisp form fails as invalid input with the reader's reason, instead of as a fault in the `convex` adapter.
- `convex:query` refuses an `address` that is not a Convex account address, instead of running the query without one.
- A `convex:query` or `convex:transact` that gets no result from its peer in time completes with Convex's `TIMEOUT` error code, after 20 seconds by default rather than 60, instead of failing as a fault in the `convex` adapter.
- A module's adapters are only those its own jar declares: loading a module no longer registers again the adapters declared on the venue's classpath, such as an embedder's, lists them as the module's in `v/info/modules` and `v/info/adapters/<name>`, or removes them when the module unloads (#618).
- A Claude Code turn on a session that has started a new process, such as one resumed just after it was stopped, gets that process's reply, instead of a late and possibly empty reply from the process before it (#649).

## [0.11.0] - 2026-11-10

### Added

- Agents have a `controller`, the principal whose authority they act with, narrowed by their `caps`: whoever creates or forks the agent, or one it names that the creator holds the authority of. Changing an agent's config or controller needs that controller's authority; `agent:info` and `agent:list` show it.
- `user:info` and `user:list` report each user's storage: workspace and DLFS drives, in bytes.
- `agent:history` reads a session's history exactly as stored, by position; `agent:sessionRead` stays for existing callers (#597).
- Agent `accepts: "anyone"` admits every caller, anonymous ones included.
- Agent template `v/agents/templates/admin`: an unrestricted administrator that asks its owner through HITL before anything destructive, irreversible, security-sensitive or externally visible.
- An LLM agent's context names who each turn comes from (COG-20 §4).
- `ucan:issue` takes `prf` to pass on part of a grant made to the venue (#636).
- `outbound/any`: the venue's standing to dial any outbound target, delegable by grant.
- Venues prove their DID by address or challenge (`auth.venueProof`, `auth.requireVenueProof`).
- An agent tool call past `toolCallTimeoutMs` names the recorded job it runs as, and its outcome reaches the agent when it ends, citing the call, after a restart too (#607).
- Model option `lateToolResults: "tool"`, also set in an agent's `modelProfile`, shows a late tool call's outcome as a `tool_call_outcome` tool result instead of a message.
- `recordToolCalls`, per agent with a venue default, records an agent's tool calls as jobs from the start.
- An MCP read-only tool call past its ceiling names a job that `grid_job_status` and `grid_job_result` can find.
- Per-user preferences at `x/preferences`, edited with the `preferences` tool and pinned by the standard and chat-bot agent templates (`adapters.preferences.maxBytes`).
- Keyrings: the venue holds keys and recovery phrases that can be used but never read, with `crypto:add-key`, `crypto:remove-key`, `crypto:list-keys` and the `key/…` abilities (#637).
- `crypto:sign`, `jwt-sign`, `decrypt`, `convex:transact` and `ucan:issue` take a held `key`; `crypto:generate-key`, `derive-key` and `generate-mnemonic` take `keyring: true` (#637).
- `auth:identity-token` signs for a `did:key` that holds its own key, and the identities nested below it (#637).
- `ucan:issue` results name their issuer as `iss`.
- Agents hold keyrings of their own, removed when the agent is deleted (#637).
- Agents can issue grants over their own resources and their owner's, and owners over their agents'.
- Audit events `keyring.add`, `keyring.remove` and `keyring.use`.
- `scheduler.maxConcurrency` bounds how many due scheduled events a venue starts at once, 2 by default (#671).
- `hitl:expire`, which the venue alone invokes when a HITL request's timeout falls due (#671).
- `agent:park-task` and the LLM agent tool `park_task` keep a task open and bring it back after a delay, or sooner when new input arrives for it; the agent's reply after a park is the task's progress, its working state over A2A, and the task goes to the back of the agent's queue.

### Changed

- Agents explicitly distinguish ordinary chat from assigned tasks before using task-completion tools; context previews include the live reply guidance.
- HTTP redirects recheck credential grants at each destination, preventing same-origin redirects from escaping a granted URL path.
- Outbound HTTP URLs are normalised before destination checks and sending, preventing dot-segment escapes from URL-scoped credential grants.
- `invoke` scopes generic operation lookup by location; direct tools use their action permissions without an invocation grant. Rebuild adapter modules with the venue.
- Requires Convex 0.8.19.
- `agent:message`, `agent:cancelTask` and a job named in an agent's context take an id with or without `0x`, as other id inputs do (#669).
- Whitespace around a hash or hex id in a path or asset reference no longer names the same thing.
- An agent of the venue's holds venue authority as far as its caps reach, all of it when unrestricted; `agent:info` shows `caps: "unrestricted"`.
- Padded values are refused where they were trimmed: `http` `method`, `wait` and integer query parameters, `pages`, `skills:import` `skillset`, MCP server URLs, venue references, `oauth:connect` `scopes` and `returnTo`, `telegram:call` `method`, Telegram targets and speech voice numbers.
- Configuration values are read exactly as written: whitespace around one is no longer removed.
- A leading slash changes nothing in any resource name, including a capability's `with` and before a DID.
- `asset:get`, `asset:getContent` and `asset:pin` check a path as a path: reading one needs `crud/read`.
- `covia:read`, `list`, `slice`, `inspect` and `aggregate`, and the `/values` routes, refuse an empty path, `/` or a DID alone, naming the namespaces to use instead: a user's record is never returned whole.
- A venue roots grants over every identity it hosts, self-sovereign users included, valid at that venue only.
- `ucan:issue` hands on only what its caller could grant: what it is root of, where its caps include `grant/<can>`, or what a presented `grant/<can>` right covers, through the grant's expiry.
- An agent's `caps` and `accepts` take no check of their own when set: `caps` can never exceed the authority of the agent's controller, so what an agent creates stays within what it can do.
- A controller has authority over the whole of the agents it controls (`g/<agent>/`), whatever its own `caps` say.
- A bare `n/` in an agent's `caps` names that agent's own notes; it used to name nothing.
- A `did:key` roots grants over the identities nested below it, at any venue; `ucan:verify` reports such a root as `owner`.
- The context an agent's config names (`config.context`, `config.loads` and the skills index) is assembled by the harness with its controller's authority, as the system prompt already was; the agent's tool calls, and the loads it or a caller adds, stay under its `caps`.
- Asking an external agent's backend (an A2A endpoint, a Claude Code project, another Covia agent) acts with the agent's controller's authority, as a native agent's thinking does, not under its `caps`; the backend job keeps that authority across a restart.
- `auth:identity-token` takes any `lifetime` the caller chooses, no longer capped at an hour.
- `ucan:issue` reads a bare `with` in the namespace the request acts in.
- Job records name the principal that made the call as `caller` and its namespace as `owner`, present only when it differs; `actor` is gone.
- Scheduled events name `caller` and `owner`; `scheduler:list` shows them in place of `by`.
- HITL requests name the asker as `caller`, not `from`, and a delegate's or agent's namespace as `owner`; `hitl:list` shows `caller`.
- A capability gate is told `{operation, input, caller, owner?}`, where `caller` is the principal that acted, also for a held grant.
- A chat bot an agent created names it `caller`, not `principal`.
- A Claude Code session restored after a restart acts as the principal that started it, with the grants it presented, and every turn checks project access again.
- A `remoteagent` call to an agent on the same venue, and an external agent served by one, resumes after a restart as its caller, with the grants it presented; one whose caller cannot act then fails, naming the agent's task.
- An agent's `outputPath` write acts as its requester stands at write time, after a restart too; the worker's task no longer records `outputPath` or the requester's context.
- A request an agent has completed or failed is settled with it after a restart, its `outputPath` written; while its cycle runs, the agent's record shows it under `resolved`.
- An agent's running work (orchestration steps, tool calls past their timeout, live Claude Code sessions, the rest of a cycle) acts under its caps as they stand at each check, and under none once it is deleted; `agent:update` no longer warns that a running transition keeps its old caps.
- The venue migrates to version 2, renaming those fields in stored records once.
- User exports are at version 2; `user:import` converts older ones, and `user:import` and `user:clone` leave out the user's jobs.
- A `covia` path given as an array takes strings only, none containing `/`, a list position written in digits as in a string path; any other element is refused (#617).
- The covia read operations and `/values` return the value at a path as stored; a path to a whole account reads its record with the venue's bookkeeping, whose layout may change.
- The covia read operations and `/values` refuse a path that names no place data could be, such as `wrok/notes` or a job id that is not hex, naming the part of it where nothing can be, where they returned nothing (#617).
- A DID starts a path only as its first element: `/did:…` and `<did>/n/`, `c/`, `t/` or `v/` name no place, and an array whose first element is a DID is that DID URL (#617).
- `v/` is the venue's public read-only view: any principal reads it, whatever its caps, and nothing changes through it (#617).
- An agent reaches its session's `c/`, and work running in a job its `t/`, without a grant; a job's record needs its owner or a grant (#617).
- A path given where an asset is wanted, as by `/assets` and `/content`, is read as data and needs `crud/read`; a bare hash is the caller's asset when their store holds it, otherwise the venue catalog's (#617).
- A user's `meta`, `generation`, `deleting` and `deleted` are venue bookkeeping that no path reads (#617).
- `user:info` and `/users/{did}` show a user's `meta` to operators only, and `user:export` leaves it out.
- A task an agent leaves open waits for a wake time, its HITL ask or a late tool call; with none, the agent's reply is the task's result, judged against a strict `responseSchema`, and a cycle with no reply fails it.
- An agent takes one chat per cycle, with the messages queued ahead of it in its session, and its reply answers that chat alone; a task's cycle takes no chat, and a chat whose cycle ends without a reply completes with no `response`.
- A `goaltree` agent's task is settled as an `llmagent` agent's: its final reply completes the task only when nothing, such as an open HITL ask, will bring the task back.
- An agent takes its work oldest first across tasks and chats; tasks used to go first.
- A forced `agent:trigger` no longer presents a parked task.
- An LLM agent's job results show an open HITL ask as still waiting, not as ended with no reason.
- A HITL answer or a late tool call's outcome goes to the task that waited for it, not to whichever task in its session runs next.
- A message sent to a task with `agent:message` is shown to the agent as from its sender, not the task's requester.
- An agent is suspended only when it cannot continue: its model setup is wrong (an `llmOperation` or `systemPrompt` entry that does not resolve among it), its provider cannot be reached, or the venue fails. Other failures, `fail_task` among them, fail only the work (#652).
- `agent:context` and `agent:step` fail with the reason when the agent's `llmOperation`, or its model's provider, does not resolve.
- A suspended agent keeps its queued work; waiting jobs say it is suspended, and the work runs after `agent:resume`.
- Cancelling an `agent:request` job takes its task out of the agent's queue.
- An agent can call only the harness tools it is offered; any other is answered as not offered.
- Goal-tree subgoals nest, up to nine below the root, and every subgoal can return with `complete` or `fail`; only the root resolves the task.
- Context, skill and tool loads work in a call with no session, and last for that call.
- Goal-tree agents are no longer told to compact after 20 turns; in both runtimes the context-budget warning alone prompts compaction.
- A login being verified when an adapter is enabled, disabled, replaced or reconfigured completes instead of failing; later logins use the new configuration.
- `covia:write`, `append` and `copy` need write authority at the nearest existing level of a path whose missing levels they create (#617).
- Listings need `crud/read` on the collection they list: `agent:list` and `GET /api/v1/agents` on `g/`, `hitl:list` on `h/`, and `GET /api/v1/jobs` on `j/`. `/status` leaves out the caller's job count without it.
- The venue keeps no caller's sign-in credential for a remote job: after a restart, a grid or remote-agent job that signed in with `authenticateAs: "caller"` ends, naming the remote job and its venue.
- A scheduled grid hop with `authenticateAs: "caller"` fails, saying to schedule it at the target venue.
- After a restart, an outbound A2A job reads its bearer secret again, so a rotated secret is used; one sent with a literal `bearerToken` ends, naming the remote task.
- After a restart, an outbound A2A job whose caller can no longer use its bearer secret (deleted, or another user's used under a grant) ends, naming the remote task, instead of waiting as `auth-required`.
- A job keeps the secret fields and output schema its operation declared when it was admitted, across a restart and later changes to the operation.
- The venue recovers jobs from its own entries for unfinished jobs, which venue version 2 adds on upgrade.
- Job records no longer carry `delegation.authRef`, and an external agent's job no longer shows `agentOwner`, `agentInteraction` or `agentBackendJob`.
- Chat jobs for messages a chat bot hands to an agent on its venue no longer show `deliveryAccepted`.
- An A2A send's job names its remote task only as `delegation.remoteId`; `remoteTaskId` is gone.
- A remote job's record shows only `delegation.remoteId`, `delegation.remoteStatus` and, once the venue stops following the remote job, `delegation.notFollowed` saying why; `protocol`, `target`, `ownsRemote` and observation health are gone, from older records too (venue version 2).
- The venue keeps no `remote-job-<id>` secrets; upgrading removes them, those left by a crash included.
- Every DID is its own namespace; scheduled fires and restored contexts keep the one they recorded.
- `Engine.context` replaces `principalContext` and `publicContext`.
- `RequestContext.of(did, proofs)` removed; use `of(did).withProofs(proofs)`.
- Discovery routes stay anonymous while public access is off.
- Deleting an agent removes the events it scheduled.
- Scheduled events fire with their caller's authority at fire time; caps are no longer stored.
- `llmagent:chat` and `goaltree:chat` run as their agent under its current caps.
- Records that name only their caller act for an owner only through an existing agent.
- A venue shutting down answers 503.
- A message to an external agent whose backend is unloaded or whose definition no longer validates answers 503, not 404.
- Storing an asset or reading a user path unauthenticated through the REST routes answers 403, not 400.
- `/run` answers 403 only when the venue refuses the run; an operation that starts and is then refused fails with 400.
- A chat bot that is not running says whether it is starting, retrying or stopped.
- Compaction summaries name the turns they stand for.
- Session titles are the first message's words, not its JSON.
- Content uploads and downloads stream, checked against their hash (#629).
- A `claudecode:session` takes no pool slot until its first turn.
- Connected accounts complete from the account that started the connect.
- Every user turn in an agent's history keeps its caller; `config.recordCaller` is gone.
- A DLFS drive is created before use; only `createDrive`, WebDAV `MKCOL`, and built-in features that need their own drive (on their first write) create one (#641).
- `dlfs:createDrive` and `deleteDrive` take the drive in `drive`; `name` stays an alias.
- `file:move` needs `crud/read` and `crud/delete` on its source.
- Creating a workspace key, file, directory or drive needs `crud/write` on what holds it.
- A cross-user write reaches only a user the venue already has.
- Archive operations authorise as file operations do.
- Refusals that were plain `RuntimeException`s are Covia exception types; a plain `RuntimeException` is a fault.
- `t/` outside a job or task reads as absent, as `n/` and `c/` do.
- `VenueServer.launch` throws a startup failure as its own type.
- `ConflictException` means two values that cannot both stand; a job, session or interaction that does not take the request is `NotSupportedException`, still 409.
- A remote agent that answers for a different task answers 502.
- A fault is reported by the scope it happened in, naming whose code it was and the exception's type, never its text, and logged once (#644).
- An exception escaping an adapter, `IllegalArgumentException` included, fails its operation as that adapter's fault: `Operation <op> failed: unexpected <type> in adapter <name>`.
- Output that breaks its operation's declared schema under strict validation is the adapter's fault and answers `/run` with 500.
- A REST refusal a route does not list answers 400; a fault answers 500.
- A store collection cancelled by `venue:gc` ends CANCELLED.
- Model provider, MCP server and A2A failures are typed; a refused operator key is a configuration error, a caller's an input error.
- A2A params that do not fit their method answer invalid params; a fault on an A2A stream arrives as one error event.
- A secret or connected account the venue cannot decrypt is refused with how to fix it; a use of one is logged for the operator.
- SQL failures quote no database text: callers get the SQLState and vendor code, or convex-db's parse and validation message; the venue logs the rest.
- Error pages outside the REST API show a fault's report, which names the request id, never its message, and a refusal answers 400 (#540).
- `covia:list`, `covia:slice` and `covia:aggregate` name a blob key in `0x` hex, as a value's JSON shows it.
- A connection opened for a `did:web` DID compares it as did:web writes it: a port is `%3A8080`, while `:8080` names a path.
- An agent cycle stopped by `agent:suspend` or `agent:delete` can no longer complete or fail its task, and its result is not merged; the task runs again after resume.
- `agent:create` and `agent:update` warn of tools that name an operation on another venue, and no longer fetch them to check them.
- An agent fetches a tool on another venue only when it calls it, not on every turn; the model sees the tool entry's name and description.

### Deprecated

- `convex:sign` and `convex:generate-key`: use `crypto:sign` (with `encoding: utf8` for text) and `crypto:generate-key`.

### Removed

- The `venue/relay` ability: users hop with `authenticateAs: "caller"` and grants.
- `auth.audience`: replaced by `auth.requireAud`.
- `FileAdapter.resolve`, which resolved a root path without authorising it.
- `answered` in `agent:chat` results: each reply answers one chat.
- `agent:info`'s `unavailableTools`: reading an agent no longer resolves its tools. `agent:create` still warns of configured tools the agent cannot use, and the agent's context names them.

### Fixed

- A venue starts when one of its agents cannot be recovered, such as one whose controller cannot act: that agent is logged and left asleep with its work queued.
- `agent:info`, `GET /agents/{id}` and an agent's event stream answer for every agent, one whose controller cannot act included.
- A DID URL naming this venue, by its `did:web` too, or a user it hosts resolves here and is never fetched over the network.
- An asset's metadata by hash is read with `asset/read` or `crud/read` over it on every route, however the reference is written: `asset:get`, `GET /assets/{ref}` and operation definitions, as `covia:read` already did.
- A venue told to stop (SIGTERM, `docker stop`) stops taking requests before its final save, then closes completely, as the tray's Close and Exit do.
- An agent's session history keeps a failed tool call's whole message; the model is shown the first 1024 characters and how many more there are.
- A model provider's HTTP 403 no longer reports a refused API key, and model call failures carry the provider's error code and message exactly as sent.
- A HITL request fails with a message saying why when the person asked loses their account, and the agent that asked is told (#674).
- A HITL grant reaches the audit log only once the answer carrying it commits (#674).
- A request, chat or message sent while its agent is being deleted fails rather than waiting for ever, as does a chat on a session being deleted.
- Two concurrent `user:create` calls for one username with different `authenticationKeys` cannot both install them.
- A request's session, an A2A agent's asset and a cycle's token usage are added to the job record without losing a change made alongside.
- A goal-tree subgoal whose model call fails reaches its parent as a failed subgoal (`{status: "failed", result}`), and a failed child leaves the frame stack.
- A `goaltree:chat` agent with `config.caps` calls its model without an invoke grant for it, as an `llmagent:chat` agent does: the model call is the harness's, not the agent's.
- `agent:context` and `agent:step` on an `llmagent` agent show a task's request turn, as the live cycle sends it.
- `agent:step` answers `compact` with the turn count a live cycle gives.
- Cancel, pause, resume and messages by id reach a just-submitted job.
- REST errors share one body: RFC 9457 problem details (`application/problem+json`), with `error` repeating `detail` (COG-21).
- Cancelling a finished job answers its record, even once it has left memory.
- A shutting-down venue sends nothing new to remote venues; status checks, cancels and requests already sent get the shutdown grace window.
- A message to a job that does not take messages answers 409 instead of being dropped.
- A malformed job id or `ucans` field answers 400.
- Memory edits made at once by a user and their agents all take effect.
- Concurrent `agent:update` calls no longer undo each other's config changes.
- A chat is no longer answered with the reply to an earlier message (#654).
- A Claude Code session restored after a restart keeps the options its call asked for (model, tools, permission mode, limits, system prompt, JSON schema), and ends if its project no longer allows its permission mode.
- A path starting with a `did:web` DID that encodes its port as `%3A` names that DID's data (#617).
- `agent:cancelTask` with a task id that is not hex fails as invalid input.
- Waiting on a cancelled job fails with the reason it was cancelled.
- An agent cycle stopped by `agent:suspend` or `agent:delete` is recorded as stopped however its transition ends, even when the agent is resumed first, and frees its session.

### Security

- `authenticateAs: "venue"` is only for the venue itself.
- `secret/use` never yields possession through `crypto:derive-key` or `crypto:jwt-decode`.
- Venue-local SQL databases are per user; the public principal has none.
- An agent of the venue's public principal acts with that principal's authority, as any owner's agent acts with its owner's: within the public caps, its harness and its tool calls alike, and not at all while public access is off.
- A Claude Code session resumes only in its own project.
- Convex calls go to the operator's peer unless `adapters.convex.anyPeer` is set.
- Every outbound venue target passes the outbound guard, with a stricter address rule.
- Credentials go only to a venue proven to hold the DID they name.
- Bearer credentials must name the venue in `aud` by default.
- OAuth connections are sealed `oauth` adapter state, gated by `oauth/*` abilities and
  revoked when their account is deleted.
- Per-agent A2A requests and tasks belong to the asker (#619).
- Capability scopes bound job and scheduled-event access in every context.
- Chat bindings authenticate each sender; unlisted senders are anonymous.
- REST secret listing, operation lookup, job streams and agent lookup check the caller.
- `auth:identity-token` refuses restricted self-tokens and the public principal, and checks its invoke grant before it uses a key.
- Errors never quote a remote service's response body, free text or full URL, nor an unexpected failure's message.
- `covia:inspect` and `GET /values/inspect` check read access as `covia:read` does.
- `dlfs:deleteDrive` and `listDrives` check the drives they act on, whatever `path` the input names.
- `agent:step` and `agent:context` refuse a deleted agent, as other agent operations do.
- A delegate acting for a user (`user/sudo`) uses the user's secrets only under a `secret/use` grant.
- An agent's pinned context and skills index show only what its caps cover.
- An agent is unrestricted only when its config says `caps: "unrestricted"`; one created without `caps`, or given `caps: null`, has no authority.
- `agent:step` needs the new `admin/agent` ability on the agent; admission to talk to an agent and `agent/…` grants do not cover it.
- Using a secret needs `secret/use` on it whoever names it, the caller or the operation it invokes: an agent uses its owner's secrets only as its caps allow, and its harness as its controller may.
- Every route to data at a path checks it as the data's owner decides, by its DID address: a grant on `<owner>/g/<agent>/n/` covers that agent's `n/`, and one on `<owner>/j/<job>` that job's record and `t/` (#617).

### Migration

- Venue-local SQL databases from earlier versions are not carried over.
- The venue changes its catalog at `w/global/…`, which `v/…` shows; a write or delete through `v/…` is refused, the venue's own included.
- A call naming a Convex peer other than the venue's needs `adapters.convex.anyPeer`.
- A private-network `did:web` identity needs its host in `adapters.http.allowedHosts`.
- Grant `oauth/use` on `x/oauth/<provider>` instead of `secret/use` on `s/oauth/<provider>`.
- A public agent's `a2a.caps` becomes `accepts: "anyone"`; beside another `accepts` it is refused.
- A delegate that acts for a user through `user:sudo` needs that user's `secret/use` grant for each secret it uses.
- Changing the config or controller of an agent its owner controls needs the owner's authority: `agent/write` alone no longer allows it for a capped agent or a delegate, including one acting through `user:sudo`.
- A `user:sudo` delegate holding `agent/create` creates agents its target controls: grant the pair only where you would grant that user's own authority.
- An agent created by another agent, or by a delegate in another user's namespace without `user:sudo`, is controlled by its creator: it acts with the creator's authority narrowed by its `caps`, not the owner's, so a creating agent's caps must cover `invoke` on the new agent's transition and model operations and `secret/use` on the model's key, and bound what the new agent's tool calls can do.
- Every narrowed context, an agent with caps or a request under a restricted token, needs `secret/use` on each of its owner's secrets it uses: a `bearerSecret`, an `apiKey`, a model's key when it calls a model as a tool, a speech key, an MCP bridge's credential, or an A2A agent's when it calls one as a tool, a secret-backed signing key or seed. Grant it in the agent's caps, bound with `nb.url` where the secret is sent, and unbound for a local use such as signing. An agent still thinks, and an external agent still reaches its backend, with the keys its controller may use.
- Review `accepts` on external agents: whoever one admits reaches its backend with its controller's authority, which its `caps` no longer bound.
- Review `auth.public.caps` for agents the venue's public principal owns: they act only as far as those caps reach.
- Pass `caps: "unrestricted"` to `agent:create` (and `agent:fromSkills`, or with a template other than `reader` or `admin`) for an agent that acts with its controller's full authority; existing agents keep the authority they had.
- To let someone other than its owner step an agent, grant them `admin/agent` on it.
- Anonymous callers need `auth.public.caps` to grant `invoke` on `v/ops/agent/request`
  and `v/ops/agent/message`, and `crud/read` on `j` to follow their jobs.
- An open chat bot's agent needs `accepts: "anyone"`, and the public scope `invoke` on
  `v/ops/agent/chat` or the bot's operation.
- A capped agent behind a chat bot needs write on the media drive to receive media.
- A grant on a folder creates nothing above it: create the folder, such as `w/reports`,
  before a capped agent writes into it.
- Recreate bots that agents created earlier, so they come from the agent.
- Agents no longer receive `via`; `mediaOperation` and `replyOperation` receive `authentication`.
- A webhook message accepted before the upgrade and not yet handled fails once.

## [0.10.0] - 2026-10-26

### Convex 0.8.18 lattice applications

- Requires Convex 0.8.18.
- Messaging intake and HITL responses commit in one venue transaction (#616).
- Venue components share atomic updates and transactions.
- Venue state is versioned, with ordered start-up migrations in one transaction (#621).
- Adapters version and migrate their own state (#621).
- Opt-in `x/<adapter>/...` views of adapter state.

### Migration

- No rollback below 0.10.0: keep the state from before the upgrade.
- External login: `auth.loginRedirectUris` replaces `auth.loginRedirectOrigins`, Microsoft
  needs `tenantId`, and legacy email accounts confirm identity links (#298).
- Creating an agent names `config.caps` the creator holds; leaving them out needs an
  unrestricted caller.

### Security

- External login uses single-use state, PKCE and OIDC nonce; matching emails never
  auto-link providers (#298).
- JWT verification rejects malformed `exp`/`nbf` claims.
- Secret store keys derived with HKDF and versioned per secret (#535).
- `sql:query` no longer applies data-changing statements; registered databases take `readOnly`.
- MCP venue-side targets require venue authority.
- User-created messaging bots no longer use the venue's credentials.
- Agent `caps`, `accepts` and `a2a.caps` confer only what their author holds.
- MCP `tools-call` and `tools-list` apply the SSRF policy.
- `bearerSecret: "oauth/<provider>"` needs `secret/use`.
- Capability-scoped agents reach only their own jobs and scheduled events, or those
  their caps cover.
- Naming another user's path needs read access to it.
- A bare `nb.gate` binds to the grant's issuer.

### Added

- MCP `tools/list` names each tool's operation in `_meta` (#558).
- Authentication method bindings, `auth.methods` (#297).
- `agent:suspend` records who suspended and why (#590).
- `p2p` adapter: an opt-in Convex P2P node (#587).
- Slack Socket Mode, agent template, skills and thread replies.
- `scheduler:list` describes each event (#583).
- `relay` handler for WhatsApp and Slack bindings (#584).
- `telegram:format`: Markdown to Telegram HTML.
- Venue `"tray": false`.
- WhatsApp voice notes, photos and files; `whatsapp:download`.
- `covia-speech` module: transcription and speech, local or over an OpenAI-compatible
  API, with live dictation.
- `user:export`, `user:import` and `user:clone` (#615).

### Changed

- Module jars use the venue's Kotlin, Jackson, Gson and Protobuf.
- The build and venue warn on JDK 25 before 25.0.3; CI requires a fixed JDK.
- Javalin 7.2.4, MCP Java SDK 2.1.0 and Logback 1.6.6.
- A standalone venue saves its root once more on shutdown.

### Fixed

- A tool called before its skill is loaded names the skills that provide it (#643).
- Expected tool failures no longer show Java class names.
- `/run` answers 400, not 500, for an operation's own failure.
- `GET /jobs/{id}` no longer reports a venue error as 404.
- Distinct secret refusals for existing, missing and undecryptable secrets (#586).
- Deleted DLFS drives stay deleted (#589).
- A deliberate agent stop survives late failures (#590).
- Discord splits long messages without breaking surrogate pairs.
- Messaging sends honour url-bound `secret/use` grants.
- Adapters share one HTTP client per class.
- Oversized messaging downloads are refused on JDK 27.

## [0.9.11] - 2026-10-15

### Security

- `secret:extract` runs only as a direct owner call (ability renamed `secret/extract`).
- `/api/v1/run` responses are never cached.

### Added

- Telegram media: attachments, images passed to the model, `telegram/download`, media
  and reply hooks.
- `crypto` adapter: hashes, Ed25519 and JWT signatures, encryption, BIP39 keys.
- `remoteagent` adapter: agents backed by A2A, Claude Code or remote Covia agents.
- `secret:list` and `secret:delete`.
- Adapter-specific job `errorCode` (#462).
- `GET /api/v1/adapters/{name}/operations`.

### Changed

- Cancelling a grid, A2A or remote-agent job completes at once, recording the remote outcome.
- Unrecorded jobs, such as `/run` calls, stay out of job status queries.
- Secret names reject `.`, `..` and control characters.
- SLF4J 2.0.20, Logback 1.6.5, A2A 1.4.0.Final, JDA 6.7.0, Telegram Bot API 10.3.0.

### Fixed

- Shutdown keeps running agents and their queued tasks.
- DLFS DID URL references with encoded paths resolve.

## [0.9.10] - 2026-10-10

### Security

- Using a secret needs `secret/use` on `<owner>/s/NAME`, with no fallback to the public
  store or the environment.
- `secret/use` grants can be bound to a destination URL.

### Changed

- Shared provider keys (`secrets.public`) are granted through `auth.public.caps`.
- MCP bridges backed by a venue secret serve other callers under a `secret/use` grant.
- SLF4J 2.0.19, A2A 1.3.1.Final, JDA 6.6.0.

### Fixed

- LangChain accepts a caller's own `s/NAME` key with a custom `url` (#568).
- Browser hardening headers leave an embedder's own policy in place (#569).

## [0.9.9] - 2026-10-09

### Security

- Social login checks `redirect_uri` against the allowed origins.
- Discord allow-lists match user ids and usernames only.
- LangChain sends the venue's key only to the operation's own endpoint.
- `X-Forwarded-*` headers are trusted only from `trustedProxies`.
- Secret deletion over REST is capability-checked and audited.
- Public status reports only the anonymous access mode (#562).

### Added

- Audit and access logs, request ids and JSON log format (#538, #547).
- Rate limiting of failed authentication (#539).
- `trustedProxies` for venues behind a reverse proxy (#539).
- Browser security headers and a documented production profile (#537).
- Account deletion: `DELETE /users/{did}` and `user:delete` (#536).
- `agent:query` answers one-off questions over a session; `agent:summarise` caches summaries.
- `agent:from-skills` builds a native agent from SKILL.md skills in one call (#484, #490).
- `skills:import` takes inline `text` and records who created a skill (#525).
- `agent:info` and `agent:list` report jobs awaiting input or authorisation (#557).
- Job records name their `parent` job and `adapter` (#500, #520).
- `GET /assets?kind=operation|data` (#530).
- OAuth provider client secrets can be `s/NAME` references (#522).
- `auth.loginRedirectOrigins` lets social login return to an app.
- `project` adapter and its skills.
- WhatsApp Cloud API and Slack Events API messaging modules.
- Remote jobs track observation health, with bounded retries.
- Online `venue:gc` can keep a checkpoint backup (#556).

### Changed

- Convex 0.8.17; LangChain4j 1.22.0 with native Anthropic options.
- Anthropic defaults move to Claude Sonnet 5.5, Opus 5.5, Fable 5.1 and Haiku 5.5.
- Anthropic structured output and thinking modes follow current Claude models (#563).
- Bearer credentials must expire (`auth.requireExp`, `auth.maxTokenLifetime`) (#534).
- A refused bearer's 401 says why (#503, #548).
- Unhandled errors answer 500 with details (#540).
- Allow-listed Telegram bots message only their allowed users (#532).
- SSE streams honour `X-Covia-Ucans` proofs; CORS exposes Covia's headers.
- Job records keep the reference that was invoked (#499).
- The default tool pack includes `covia:inspect` (#514).
- `skill_load` returns a structured result (#504).
- Startup logs one line per adapter.

### Fixed

- Concurrent creates of the same agent: exactly one succeeds.
- Tasks and messages never land on a just-removed agent; deleted jobs stay deleted.
- Last-modified stamps never move backwards.
- A2A continuations of a completed task report its final state (#506).
- Replies to an `a2a:send` job waiting for input reach the remote task (#507).
- Remote job waiters no longer hang after polling stops (#513).
- HTTP credential references are preserved in persisted job inputs (#561).
- `operations.log-config-file` is honoured (#538).
- Authentication refusals no longer echo exception text.
- Agent operations describe their inputs and outputs.
- Module skills no longer shadow the venue's connection skills (#510).
- External DIDs list their authentications; `stats.users` counts every user (#524).
- An agent wake never overwrites a newer suspend.
- Windows launches no longer warn about example content checksums.

## [0.9.8] - 2026-09-03

### Added

- Private `/run` calls (`private: true`) leave no job behind.
- `providerOptions` pass provider-native fields such as Claude thinking and effort.
- Convex keys generated into the caller's secret store, signing without exposing the seed.
- `convex:encode-cad3` and `convex:decode-cad3`.
- Connection catalog for 20 providers, with discovery and status.
- HTTP operations resolve `{s/NAME}` in URL paths and default to JSON bodies.
- Job-free reads for DLFS browsing and venue users (#474, #476).
- `memory:recall`.
- `operation.activityLabel` for in-flight tool-call labels (#463).
- Agent admission policy `config.accepts` (#447).
- Turn provenance names a foreign caller's user, agent and venue.
- Etch garbage collection at startup and online with `venue:gc` (#451, #452).
- In-flight jobs finish or suspend cleanly at shutdown (`shutdown.graceMs`).

### Changed

- Convex 0.8.16.
- `secret:set` overwrites only when asked.
- llmagent and goaltree share one durable context frame; prompt caching is on by default.
- `agent:request` and `agent:chat` jobs survive a venue restart.
- `agent:update` works on a running agent.

### Fixed

- Agent skill and tool loading is checked against the advertised surface (#477).
- Tool bindings and tool-call ids stay consistent across replays (#470, #471, #472, #479).
- Anthropic thinking blocks survive tool calls.
- Compaction keeps current skills, tools and context.
- Long DLFS names survive an Etch reopen (#469).
- Agents keep their final state across shutdown.
- Missing `readOnly` metadata warns instead of stopping an adapter (#459, #465).
- OAuth login callbacks carry a pseudonym, never the user's email (#448).
- Module jars carry their real dependencies, without bundled venue libraries.
- `covia-documents` logs through SLF4J.
- Quiet builds and clean shutdowns.

## [0.9.7] - 2026-08-29

### Added

- `agent:reloadContext` rebuilds a session's cached prefix.
- `agent:compactSession` compacts an idle session, keeping its full history for audit.
- `v/ops/venue/show-config`: a public view of the venue's effective behaviour.
- Live agent events over `GET /agents/{id}/sse` (#394).
- `agent:chat` results name every chat a reply answered (#416).
- `http:*` follows redirects safely (#423).
- `covia-documents` module: PDF and Office text extraction (#427).
- Connected accounts: the `oauth` adapter connects users to OAuth providers for `http:*`.
- OAuth 2.1 authorization server for registered clients (`auth.oauth.provider`).

### Changed

- llmagent and goaltree share one durable session frame, with an opt-in `compact` tool.
- Agent context separates trusted instructions from data (#434, #436).
- `context_unload` accepts several keys.
- Agent loads append to history once, keeping the cached prefix stable (#443, #445).
- `agent:update` refreshes session skill catalogs only when they change (#438).
- An A2A `SendMessage` with a `contextId` is its own task (#416).
- `adapters.http` configures the user agent, allowed and blocked hosts, and redirects.
- The Telegram skill keeps bot management in its own child skill.
- Module fat jars are published as GitHub Releases artifacts.

### Fixed

- Releases include the `covia-documents` module jar.
- An agent's `hitl:request` returns at once and wakes the session on answer (#442).
- Session input is fenced against superseded runners.
- Skill loads keep Anthropic cache marks in place (#446).
- `config.context` honours `volatile` (#444).
- Parallel Anthropic tool calls stay valid alongside context loads (#441).
- Context budget notices give accurate advice (#437).
- Personal venues can grant capabilities to the users they issued (#440).
- An LLM timeout fails only that cycle's inputs (#439).
- Telegram startup failures warn once (#435).
- `covia:inspect` validates `path` and `paths`.
- `agent:context` shows loaded exchanges (#418).
- An embedded venue reports its own version (#420).
- `http:*` sends a descriptive `User-Agent` (#422) and accepts numeric and boolean
  header and query values.
- A venue that fails to start says why in one line.
- `GET /api/v1/status` answers when public access is off, so clients can find a venue.

## [0.9.6] - 2026-08-27

### Added

- Cancel with a reason.
- `config.systemPrompt` may come from a workspace path, file, operation or job.
- Loads take `text`, `op`, `job` or `ref` sources at every tier.
- Volatile loads render after the cached prefix.
- Recurring scheduled events (`repeat: {every}`) (#407, #408).
- Parallel tool calls in the agent cycle.
- `v/ops/skills/parse` and `v/ops/skills/import` for SKILL.md files, which also resolve
  as skills from `file://` and `dlfs/` references.
- `covia-sonnylabs` module: prompt scanning through the SonnyLabs AI firewall.

### Changed

- `agent:chat` accepts concurrent chats on one session.
- Loaded context renders as tool exchanges.

### Fixed

- Agent session and pinned-skill interoperability (#411, #412, #413, #415).
- SKILL.md folded and multi-line descriptions parse; unknown keys are reported.

## [0.9.5] - 2026-08-25

### Migration

- Remote `grid:run` and `grid:invoke` take an explicit `authenticateAs`.
- UCANs are grants, presented through `ucans`; a bearer UCAN has empty `att` and the
  receiving venue as audience.

### Added

- `v/ops/venue/restart`, including upgrade to a new jar.
- `v/ops/user/sudo`: run one operation in another user's namespace, capability-checked.

### Changed

- Agent capabilities are additive: `config.caps` plus presented grants.
- Attribution in agent conversations is provenance, not instruction (#405).

### Fixed

- Structured tool results reach the model.
- Cross-user execution is explicit through `user:sudo` (#406).
- Listings tolerate entries vanishing mid-traversal (#404).
- Telegram and Discord templates discover the venue skill library (#409).

## [0.9.4] - 2026-08-24

### Migration

- Skill directories move from `config.skills` to `config.skillsets`.
- `v/ops/skills` becomes `v/ops/skills/list` and `v/ops/skills/read`.
- Harness tools are opt-in by name in `config.tools`.
- Explicit MCP URL paths are used verbatim.
- Timeline cycle token totals and tool failures come from `inferences`.

### Added

- `covia-discord` module: Discord bots for agents and operations.
- Hierarchical skills and skillsets; the venue skill library starts at `v/skills/root`.
- Model definitions as data assets under `v/models/`, with per-model hints and budgets.
- Prompt caching on Anthropic.
- Timeline entries record every inference (#392).
- `agent:step` runs one harness iteration on a supplied reply.
- `agent:context` simulates a call and reports tool provenance (#393).
- `GET /api/v1/assets?expand=metadata` (#381).
- `lattice` venue skill and `/agent-test-drive` skill.
- Clearer skill errors: `agent:create` names missing sources, `skill_load` lists the
  available skills and reports newly revealed ones.

### Changed

- Convex 0.8.15.
- Agent operations accept `g/<id>` and `<did>/g/<id>` paths (#375).
- llmagent and goaltree share harness tools, task tools and completion rules.
- `toolCalling: false` is honoured end to end.
- Agent context assembly is one shared, cache-friendly sequence.

### Fixed

- Anthropic `maxTokens` default, with one retry on truncation (#391).
- `GET /api/v1/values/*` honours delegation proofs (#399).
- Explicit MCP endpoints keep their path (#398).
- `VenueHTTP` instances share one HTTP client (#400).
- Malformed secret records fail visibly (#402).
- The prompt cache stays warm across turns.
- Skills without a `name` index by path.

## [0.9.3] - 2026-08-19

### Added

- Asset references (hashes, paths, DID URLs) resolve across HTTP and the Java client.

### Changed

- Javalin 7.2.3, LangChain4j 1.19.0, MCP Java SDK 2.0.1, Logback 1.6.3.

### Fixed

- DLFS timestamps, signer policies and streamed blobs on Convex 0.8.14 (#387).
- Module reloads replace their adapters (#386).

## [0.9.2] - 2026-08-17

### Added

- `covia-telegram` module: Telegram bots for agents and operations.
- `covia-claude-code` module: drive Claude Code in venue-authorised projects.
- Runtime adapter lifecycle: enable, disable and configure adapters, load and unload
  modules; `/adapters` skill.
- LangChain providers `mistral` and `openrouter`.
- Adapters publish their own skills, config and facts under `v/adapters/<name>/`.
- `covia` and `venue` agent skills.
- Job-free `GET /api/v1/schedules` and `GET /api/v1/assets?scope=own` (#369, #382).
- `GET /api/v1/assets/content/<ref>` (#368).
- `responseSchema` on `agent:request` (#376).
- `v/info/url` and DLFS WebDAV details in `v/info`.

### Changed

- Convex 0.8.13.
- Unresolved skill sources no longer produce warnings.

### Fixed

- MCP `covia_list` accepts `fields` as a JSON string (#379).
- `agent:request` delegation turns record the calling job (#378).
- Relative config paths work with `java -jar covia.jar`.
- Asset refs ending in `content` resolve (#368).
- An empty `complete_task` delivers the turn's text.

## [0.9.1] - 2026-08-13

### Changed

- The `vault` adapter targets a neutral `vault` drive, configurable per application.
- Named-user key-pair JWTs carry the DID document's key id (#352).
- Legacy UCAN JWTs without the `ucv` marker verify again (#353).

### Fixed

- Asset hashes are scoped to the caller's `/a` namespace (#368).

## [0.9.0] - 2026-08-10

UCAN JWTs use the versioned Convex profile (Convex 0.8.11): re-issue outstanding
grants and use covia-sdk / covia-sdk-py releases that emit it.

### Added

- Operator-declared venue identity (`did`), with `did:web` federation (#343).
- `file:move` and `file:copy` (#321).
- Outbound A2A agents as assets (#340).
- Result-oriented run execution (#316).
- Agent session titles.
- DLFS roots scoped to subpaths (#326).
- Venue admission documented and exposed (#318).
- Encrypted Etch stores (`etch` config).

### Changed

- Convex 0.8.11: genuinely non-expiring UCANs (#322).
- Configurable HITL grant expiry (#314).
- Agent creation is exclusive (#329).
- Structured admission errors (#327).
- A2A Java SDK 1.2.0.Final.

### Fixed

- Standard bearer auth for outbound A2A (#339).
- A2A long-turn reattachment (#338).
- Typed and nested tool results preserved in agent loops (#334).
- Unavailable configured agent tools surfaced (#317).
- Denied CORS origins get 403 (#320).
- Actionable MCP connection failures.
- Orchestrator strict schemas resolved at the target venue.
- Reliable agent session title updates.
- Asset content semantics and bound agent shutdown (#331, #333).
- Agent execution durability (#332).

## [0.8.0] - 2026-07-31

### Added

- `covia-python` and `covia-python-adapter`: Python operations on embedded CPython, as
  fixed scripts or per-user stateful instances.

### Changed

- Releases publish checksummed Python and SQL module jars.

### Fixed

- Anonymous callers never share Python instances.

## [0.7.0] - 2026-07-30

### Added

- HITL requests (COG-16): typed asks and echo-consent grants over the per-user `h/` inbox.
- HITL `token` ask for cross-venue access (COG-19, #292).
- Agents are sub-principals with their own DID (#280); job records name the acting agent.
- `ucan:issue` granting surface (COG-17).
- Federated job observation carries caller proofs.
- Authenticated callers get public-user access (#254).
- Archive adapter (zip/jar); `file` reads see into archives.
- Orchestration array bindings (#281) and bounded `foreach` steps.
- Structural agent output handoffs (`go.outputPath`).
- Job-free reads of task and session state.
- Named venue-user keys with rotation, revocation and short-lived client credentials.
- MCP discovery metadata says how to authenticate.
- Configurable venue root page.
- Config validation, with opt-in strict mode.

### Changed

- Convex 0.8.10, LangChain4j 1.18.1, Logback 1.6.1, A2A 1.1.0.Final.
- Agents hold no granting authority (COG-17).
- Private Network Access on by default for loopback venues (#286).
- MCP tool schemas work with strict client SDKs (#275).
- Scheduled events are owned by the user and fire as the agent that queued them.
- Hardened job lifecycle.
- Caller-side polling timeouts no longer fail jobs.
- Job pause and resume are adapter opt-in.
- Time-bounded agent LLM calls (`llmTimeoutMs`).
- Read-only default agent tool pack (#60).
- Bare UCAN grant resources mean the issuer's own namespace.
- Prompt-cache-friendly agent context.
- MCP tools carry operation safety annotations.

### Removed

- Wire self-attenuation on `/invoke`: presented proofs only add (#131).
- MCP `notifications/jobUpdate` broadcast (#274).

### Fixed

- The GHCR venue image is anonymously pullable (#212).
- Failed agent tool calls recorded once (#290).
- Cross-user lattice writes work with a `crud/write` proof (#295).
- `GET /assets/{id}/content` serves every content kind (#289).
- Sessions recover from a mid-call abort (#271).
- A failed orchestration step stops its dependents; specs are validated up front (#281).
- `a/<hash>` references resolve without a leading slash.
- MCP sessions are bound to their creator.
- MCP-supplied UCAN proofs are never persisted.
- Revoked named-user keys lose access immediately.
- MCP configuration is validated.

## [0.6.0] - 2026-07-17

### Added

- Agent skills: instruction and tool bundles agents load on demand.
- Venue skill library: 20 skills covering every Covia mechanism.
- `v/ops/skills` lists and reads skills; in the default MCP tool palette.
- Skills-first agent templates: `skilled`, `reader` and `minimal`.
- Venue modules ship their own skills.
- `langchain:models`: provider and model discovery (#221).
- Per-agent A2A publishing (`a2a.public`, `a2a.caps`).
- `agent:request` with `sessionId` reports back into a conversation.
- Token usage on jobs, timelines, sessions and `agent:context` (#217).
- Capability gates (#216).
- MCP tool bridging: external MCP tools as catalog operations (#80).
- `operation.default`: declarative argument defaults.
- Venue modules: external adapter jars loaded at boot (#226).
- `covia-sql` module: per-user databases and registered JDBC connections (#227).
- Typed outputs on Anthropic (#81).
- `temperature` and `topP` on all LangChain operations (#218); venue-level Ollama URL (#224).
- `agent:create` warns on raw credentials in `config.apiKey`.
- System tray icon on desktop launches.

### Changed

- Convex 0.8.9.
- MCP tool results and schemas pass through as declared.
- DLFS WebDAV advertises `DAV: 1` only.
- `GET /api/v1/agents` returns enriched entries (#233).
- `GET /api/v1/jobs` is paged; job stats on `/status` (#229).
- A persistent store without a configured venue identity refuses to start (#232).
- `covia-sql` supports single-column tables.
- Agent lifecycle tools run as real, owner-attributed jobs.

### Fixed

- Loopback venues answer on both 127.0.0.1 and ::1 (#231).
- Outbound A2A: SSRF checks, correct endpoint URLs, task polling for anonymous
  senders and use as an agent tool (#234).
- Task input reaches models as plain text or JSON (#215).
- Text-form control tool calls are honoured (#215).
- A task that exhausts its loop budget fails cleanly (#215).
- Job SSE streams send every status change and close at the end (#225).
- Job SSE content negotiation (#222).
- Bridged MCP tool errors carry the remote error (#80).

## [0.5.0] - 2026-07-15

### Added

- Lattice-resident goal-tree frames: durable, observable, resumable after a crash.
- Venue identity from a PKCS12 keystore (#208).
- Startup guard against the wrong venue key (#208).
- Resource-scoped `invoke` grants (#211).
- `agent:create` warnings for non-tool-capable models and unresolvable tools (#205).
- Configurable tool-loop iteration limit.
- User activity stamps.
- Java client parity: private jobs, `ucan:verify`, job-free reads.

### Changed

- Crash recovery stabilises jobs, never re-executes (#214).
- Capability denials name the missing capability (#206, #209, #211).
- Agent tool failures visible through `agent:context` (#211).

### Fixed

- Job SSE stream route (#200).
- Suspended or deleted agents no longer hang callers (#201, #202).
- MCP tool calls keep scalar results.
- Crash resume never re-dispatches a pre-crash tool call (#214).

## [0.4.0] - 2026-07-10

### Added

- Cross-venue trust: self-sovereign grants and identity tokens (#100).
- `ucan:verify`.
- Client-side UCAN minting.
- Rate limiting and backpressure.
- Cross-user DLFS access under UCAN proof (#98).
- Reference-addressed content: assets, lattice values and DLFS paths through one resolver.
- LangChain vision and `maxTokens` on Anthropic (#198).
- Audience-bound client authentication (#199).
- Job-free agent reads: `GET /api/v1/agents` (#180).
- Authenticated A2A agent catalogue (#187).
- Values API field projection (#191).
- Private jobs (#192).
- Context scope chain: agent, session and frame (#142).
- Per-turn caller attribution in session history (#84).
- `covia:slice maxSize` (#78).
- `agent:deleteSession`.
- Maven Central publishing under `ai.covia` (#33).

### Changed

- Convex 0.8.8; UCAN verification on Convex's authority layer (#196).
- DLFS capability resources use DID-scoped paths (#196).
- Job reads are delegable; mutations stay owner-only (#102).
- Job deletion is permanent.
- One canonical agent `config` (#144).
- Harness tool misuse fails at the point of use (#143).
- `asset:store` validates `metadata.content` (#173).
- Agent templates hand off by reference (#71).

### Fixed

- Confused deputy in cross-user DLFS writes.
- `dlfs:write` from a plain content asset.
- `/openapi`, OpenAPI route parameters, build version and ReDoc.
- Jetty URI compliance (#153).
- Maven Central snapshots endpoint.

## [0.3.0] - 2026-07-06

### Added

- Job-free lattice reads: `GET /api/v1/values/*` (#177).
- Secret deletion through `covia:delete` (#166).
- `did:web` alias publication for public hostnames (#167).
- `POST /invoke` `wait` window (#140).
- Optional output-schema validation (#51).
- LLM providers Gemini, xAI and DeepSeek (#158).
- Configurable HTTP `bindAddress` (#129).
- Venue-wide agent defaults.
- Build version in `GET /status` (#139).

### Changed

- Durable deletions: the venue lattice is a single whole-value node (Convex 0.8.7).
- Tool-call arguments parsed once at the wire boundary (#58, #89).
- `schema:*` operations never reparse JSON-looking strings.
- Adapter asset installation fails loudly (`strictAssets`).
- Convex 0.8.6, Javalin 7, Jetty 12 (#152); MCP SDK 2.0.0 (#156); A2A 1.0.0.Final (#155).
- Agents strict-allowlist tools by default (#92, #134).
- `covia:write` requires a `value`.
- Assets retrievable by lattice address (#150).
- Default Anthropic model `claude-sonnet-4-6`.
- Private Network Access behind `allowPrivateNetwork` (#130).
- CRUD operations return meaningful outcomes (#132, #147).

### Security

- Capability enforcement: read-only public ceiling and `auth.public.caps` (#148).
- JWT audience validated; UCANs classified by `att` (#149).
- UCAN bearer signatures bound to the claimed issuer.
- Failed bearer verification is a hard 401.
- Malformed JSON bodies return 400.

### Fixed

- Path navigation surfaces abnormal errors (#175).
- Remote-fetch failures are errors, not "not found" (#174).
- `v/` startup writes after restart (#159).
- Ordered job listings under concurrency.
- Tool-loop exhaustion fails the task (#138).
- Deep-write shape conflicts surfaced.
- Indefinite blocking paths bounded.
- Token attenuation enforced on `/invoke` (#131).
- Agent run loop executes as the owner (#91).

## [0.2.0] - 2026-06-15

### Added

- User memory: one `memory` tool over a durable per-user list.

### Changed

- Cross-venue references denote definitions: `did:web` refs fetch hash-verified and run
  locally; `grid:run` and `grid:invoke` execute remotely.
- `did:web` port encoding and localhost http.
- Named catalog references resolve at the publisher.
- `asset:pin` adopts verified remote assets.
- Fetched definitions cached by content hash.
- Agent context resolution fails loudly.

### Fixed

- `covia:delete` is durable.

## [0.1.0] - 2026-06-12

First release under independent SemVer per artifact, with TypeScript SDK 1.5.0 and
Python SDK 0.2.0.

### Added

- Grid scheduler for deferred invocation.
- Goal-tree progressive ancestor compaction.
- Per-user secret bootstrap from venue config.
- Persistence resilience: periodic fsync.
- README, CONTRIBUTING, SECURITY, changelog and CI gate.
- Docker image `ghcr.io/covia-ai/covia`, with a `:stable` channel.

### Changed

- Convex 0.8.5 from Maven Central.
- Consistent `GET /assets`; `asset:list` scoped to the caller.
- Strong consistency for lattice CRUD.
- Hardened deployment.
- Licensing: platform EPL-2.0, SDKs Apache-2.0.

### Fixed

- LangChain fails fast on a missing API key (#91).
- `agent:trigger` waits are cancellable.

## [0.0.1] - 2026-01-23

Initial public release: venue server with the adapter framework, lattice-backed
content-addressed assets, the async job model with SSE, multi-protocol surface
(REST / MCP / A2A / DID), and strategy-based authentication.

[Unreleased]: https://github.com/covia-ai/covia/compare/0.12.1...HEAD
[0.12.1]: https://github.com/covia-ai/covia/compare/0.12.0...0.12.1
[0.12.0]: https://github.com/covia-ai/covia/compare/0.11.0...0.12.0
[0.11.0]: https://github.com/covia-ai/covia/compare/0.10.0...0.11.0
[0.10.0]: https://github.com/covia-ai/covia/compare/0.9.11...0.10.0
[0.9.11]: https://github.com/covia-ai/covia/compare/0.9.10...0.9.11
[0.9.10]: https://github.com/covia-ai/covia/compare/0.9.9...0.9.10
[0.9.9]: https://github.com/covia-ai/covia/compare/0.9.8...0.9.9
[0.9.8]: https://github.com/covia-ai/covia/compare/0.9.7...0.9.8
[0.9.7]: https://github.com/covia-ai/covia/compare/0.9.6...0.9.7
[0.9.6]: https://github.com/covia-ai/covia/compare/0.9.5...0.9.6
[0.9.5]: https://github.com/covia-ai/covia/compare/0.9.4...0.9.5
[0.9.4]: https://github.com/covia-ai/covia/compare/0.9.3...0.9.4
[0.9.3]: https://github.com/covia-ai/covia/compare/0.9.2...0.9.3
[0.9.2]: https://github.com/covia-ai/covia/compare/0.9.1...0.9.2
[0.9.1]: https://github.com/covia-ai/covia/compare/0.9.0...0.9.1
[0.9.0]: https://github.com/covia-ai/covia/compare/0.8.0...0.9.0
[0.8.0]: https://github.com/covia-ai/covia/compare/0.7.0...0.8.0
[0.7.0]: https://github.com/covia-ai/covia/compare/0.6.0...0.7.0
[0.6.0]: https://github.com/covia-ai/covia/compare/0.5.0...0.6.0
[0.5.0]: https://github.com/covia-ai/covia/compare/0.4.0...0.5.0
[0.4.0]: https://github.com/covia-ai/covia/compare/0.3.0...0.4.0
[0.3.0]: https://github.com/covia-ai/covia/compare/0.2.0...0.3.0
[0.2.0]: https://github.com/covia-ai/covia/compare/0.1.0...0.2.0
[0.1.0]: https://github.com/covia-ai/covia/compare/0.0.1...0.1.0
[0.0.1]: https://github.com/covia-ai/covia/releases/tag/0.0.1
