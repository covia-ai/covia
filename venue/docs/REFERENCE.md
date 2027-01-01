# Covia Venue — Adapter and API Reference

Companion reference to [`../AGENTS.md`](../AGENTS.md).

## Adapter Reference

| Adapter | Purpose | Operations |
|---------|---------|------------|
| `grid` | Invoke operations locally or across venues | `run`, `invoke`; compatibility queries `jobStatus`, `jobResult` (prefer `job`) |
| `job` | Universal Job inspection and control, local or remote; Grid Job reads remain compatibility entry points | `status`, `result`, `cancel`, `pause`, `resume`, `message` |
| `remoteagent` | Covia agent proxy on a local or remote venue; selected by `g/<id>/agent.adapter`, used through `agent:chat` / `agent:request` | internal transport |
| `p2p` | The venue's [Convex P2P node](CONFIG.md#p2p-network-adaptersp2p), off unless `adapters.p2p.join`, and [private saved peers](CONFIG.md#private-saved-peers) available offline | `peers`, `connect`, `saved`, `save`, `forget` |
| `social` | [Local rooms](adapters/SOCIAL.md) with filtered summaries at `x/social/room`, [public directories](adapters/SOCIAL.md#public-directories) and [joined public rooms](adapters/SOCIAL.md#agent-operations-in-joined-public-rooms) with exact agent grants | `room/create`, `room/list`, `room/post`, `room/read`, `room/wait`, `room/update`, `room/delete`, `public/directory`, `public/room/read`, `public/room/post`, `public/room/wait` |
| `tailscale` | The Tailscale daemon on the venue's host, read through its LocalAPI socket; venue-owned (`adapters/TAILSCALE.md`) | `status`, `peers`, `whois` |
| `convex` | Convex blockchain, CAD3 conversion, and secret-backed Ed25519 keys | `query`, `transact`, `generate-key`, `sign`, `decode-cad3`, `encode-cad3` |
| `convex-peer` | [Embedded Convex test network](CONFIG.md#embedded-convex-peer-adaptersconvex-peer), off by default. In-memory consensus and optional loopback TCP | `status`, `start`, `stop` |
| `crypto` | Local cryptography in Convex formats; secret-backed and held keys, JWTs and BIP39 phrases (see `CONFIG.md#cryptography-crypto`) | `hash`, `generate-key`, `public-key`, `sign`, `verify`, `encrypt`, `decrypt`, `generate-mnemonic`, `validate-mnemonic`, `derive-key`, `jwt-sign`, `jwt-verify`, `jwt-decode`, `add-key`, `remove-key`, `list-keys` |
| `mcp` | Model Context Protocol client, bridging, and the MCP access point for access tokens, with MCP token operations (`ACCESS_TOKENS.md`) | `tools-list`, `tools-call`, `add-server`, `add-tool`, `remove-server`, `refresh`, `create-token`, `update-token`, `delete-token`, `list-tokens`, `get-token` |
| `token` | Access tokens: scoped bearers acting with their issuer's authority within caps, accepted at the access points they name; the store other adapters build on, with a read-only user view at `x/token` (`ACCESS_TOKENS.md`) | `create`, `update`, `delete`, `list`, `get` |
| `callable` | Callables: functions a principal publishes for others to call, running an operation with the issuer's authority within caps, admitted by `callable/call` or a gate operation; invoked as an operation by its path `<owner>/x/callable/<name>`; read-only user view at `x/callable` (`CALLABLES.md`) | `create`, `update`, `delete`, `list`, `call`, `gates/anyone`, `gates/callers` |
| `rule` | Rules: requirements a principal places on resources of its own, each a capability with a gate or url caveat that every use of the resource must satisfy, whatever let the request in; read-only user view at `x/rule` (`RULES.md`) | `create`, `update`, `delete`, `list`, `gates/owner` |
| `a2a` | Agent-to-Agent protocol client — remote agent cards, tasks and message relay | `send`, `get-task`, `cancel`, `agent-card`, `import-agent`; `raw/agent-card` reads a card before importing it; diagnostics against a bare URL `raw/send`, `raw/get-task`, `raw/cancel` |
| `langchain` | AI/LLM models | `openai`, `ollama`, `anthropic`, `gemini`, `xai`, `deepseek`, `mistral`, `openrouter`, `models` |
| `http` | HTTP requests (SSRF-protected, bounded validated redirects, default User-Agent, a limit on a response's size; `adapters.http`) | `get`, `post` |
| `websocket` | WebSockets kept open to other servers for users and agents, whose messages wake a session, run an operation or wait to be read (`adapters/WEBSOCKET.md`) | `connect`, `send`, `receive`, `list`, `close` |
| `connections` | Service connection catalog; owns provider skills and reports transport/credential presence without reading secrets | `list`, `status` |
| `jvm` | JVM utilities | `stringConcat`, `urlEncode`, `urlDecode` |
| `file` | Filesystem (root-jailed); reads see into archives via `x.zip!/entry` | `roots`, `list`, `tree`, `read`, `create`, `write`, `append`, `move`, `copy`, `delete`, `mkdir`, `stat`, `setMetadata` (DLFS targets) |
| `archive` | Zip/jar archives over file roots (zip-slip + zip-bomb guarded) | `list`, `extract`, `zip` |
| `schema` | JSON Schema | `validate`, `validateAll`, `infer`, `coerce`, `check` |
| `json` | JSON value utilities | `merge`, `cond`, `assoc`, `select` |
| `orchestrator` | Multi-step workflows | Custom orchestration |
| `covia` | Lattice CRUD | `read`, `write`, `copy`, `delete`, `append`, `slice`, `list`, `inspect`, `aggregate` |
| `asset` | Content-addressed assets | `store`, `get`, `content`, `list`, `pin` |
| `agent` | Agent lifecycle, conversations, sessions and tasks | `create`, `fromSkills`, `fork`, `update`, `delete`, `suspend`, `resume`, `list`, `info`, `query`; `chat`, `request`, `message`, `trigger`; `sessions`, `history`, `updateSession`, `renameSession`, `compactSession`, `summarise`, `reloadContext`, `deleteSession`; `cancelTurn`, `cancelTask`, `parkTask`, `completeTask`, `failTask`; `context` and `step` for inspecting what a model would see; legacy `sessionRead` (use `history`) |
| `llmagent` | LLM agent transitions | `chat` |
| `goaltree` | Goal-tree agent planning | `chat` |
| `hitl` | Human-in-the-Loop (COG-16) | `request`, `respond`, `list` over the per-user `h/` inbox; `expire` (venue-only, fired by a request's scheduled timeout) |
| `notify` | [Durable notifications](AGENT_NOTIFICATIONS.md) with shared history and independent active entries | `send` (an agent to its owner), `withdraw`, `publish`, `subscribe`, `unsubscribe`, `subscriptions`, `poll`, `wait`, `get`, `digest`, `mark-read`, `archive`, `history`, `prune` |
| `project` | Projects as a work breakdown tree at `w/projects/<pid>` (`PROJECT.md`); publishes the `projects` skill family | none yet — skills only |
| `dlfs` | Decentralised file system; entries carry application metadata (`DLFS_ADAPTER.md`) | `listDrives`, `createDrive`, `deleteDrive`, `renameDrive`, `list`, `tree`, `read`, `create`, `write`, `append`, `mkdir`, `delete`, `stat`, `setMetadata` |
| `vault` | Personal vault (configurable-drive DLFS wrapper) | `read`, `create`, `write`, `list`, `mkdir`, `delete`, `setMetadata` |
| `secret` | Secret store | `set`, `list`, `delete`, `extract` (direct owner `/run` only, never the public principal) |
| `memory` | Per-user agent memory (one vector at a path, default `w/memory`; each edit one atomic update) | `memory` (commands `recall`, `remember`, `update`, `forget`), `memory-recall` |
| `identity` | [Private owner notes](IDENTITY_NOTES.md) for named tokens and agents, available on demand to authorised local agents | `get`, `set` |
| `preferences` | Per-user preferences: one map per user in adapter state, read-only at `x/preferences` (`PREFERENCES.md`) | `preferences` (commands `set`, `remove`, `append`, `insert`, `merge`) |
| `skills` | Agent skills discovery and SKILL.md import (see `SKILLS.md`) | `list`, `read`, `parse`, `import` |
| `ucan` | Capability tokens — granting surface (COG-17) | `issue`, `verify` |
| `scheduler` | Deferred grid-op invocation, one-shot or `repeat.every`; tracked fires are durable Jobs (`GRID_SCHEDULER.md`) | `schedule`, `cancel`, `trigger`, `list` |
| `auth` | Authentication and identity | `whoami`, `identity-token` (caller-only bearer saved as a secret) |
| `oauth` | Connected accounts — OAuth 2.0 grants held for users; `http:*` attaches tokens via `bearerSecret: "oauth/<provider>"` | `connect`, `complete`, `status`, `disconnect` |
| `user` | Explicit user registration, operator account deletion and discovery (arbitrary DIDs; venue-managed did:web usernames), and a user's settings | `create`, `delete`, `info`, `list`, `update-config`, `set-config`, `sudo`, `export`, `import`, `clone`, `authentication-add`, `authentication-list`, `authentication-revoke` |
| `venue` | Venue administration — runtime adapter/module lifecycle and process restart (venue-owned; `CONFIG.md`) | `adapters`, `adapter/enable`, `adapter/disable`, `adapter/configure`, `adapter/restart`, `module/load`, `module/unload`, `restart`, `gc`, `show-config` |
| `test` | Testing; also a second access-token access point that no route serves (`ACCESS_TOKENS.md`) | `echo`, `delay`, `fail`, `never`, `hold` (finishes when the test releases its gate), `holdstart` (as `hold`, inside its own invocation, so its start waits too), `random`, `chat`, `pause`, `taskComplete`, `failllm` (a model call that fails as the agent's `model` names: `setup`, `unavailable`, `value`, `content`, `bug`, `long-setup`), `step` (an agent transition scripted by its input: hold at a gate, complete, fail or park the task, fail the cycle, yield) |

### Module Adapters

Shaded module jars, not in `covia.jar` — see [`CONFIG.md`](CONFIG.md) ("Venue modules"):

| Adapter | Module | Purpose | Operations |
|---------|--------|---------|------------|
| `sql` | covia-sql | Venue-local convex-db and operator-registered JDBC databases | `query`, `execute` |
| `python` | covia-python-adapter | Operator-configured Python operations, offered to others through callables | configured ops |
| `telegram` | covia-telegram | Telegram bots (operator-declared or user-created) routing chats and media to agents or handing Updates to operations; Bot API access in Telegram's own shapes | `send`, `call`, `download`, `create`, `delete`, `bots`, `format` |
| `discord` | covia-discord | Discord bots (operator-declared or user-created) routing DMs and mentioned guild messages to agents or operations; Discord REST API access | `send`, `call`, `create`, `delete`, `bots` |
| `whatsapp` | covia-whatsapp | WhatsApp Cloud API phone bindings with signed callbacks, durable intake and text replies; voice notes, photos and files reach agents as attachments (shared `MessagingMedia`, optional `mediaOperation`) and operations as raw messages for `download`; `relay` bindings serve many principals at `/relay/whatsapp/<binding>` | `send`, `download`, `create`, `delete`, `bots` |
| `slack` | covia-slack | Slack workspace bindings with DMs/channel mentions over signed Events API callbacks or Socket Mode, durable intake and thread replies; `relay` bindings as for WhatsApp | `send`, `create`, `delete`, `bots` |
| `sonnylabs` | covia-sonnylabs | SonnyLabs AI-firewall scanning for prompt injection and related LLM safety findings | `scan` |
| `documents` | covia-documents | Readable text from PDF and Office documents (PDFBox, POI) behind `mode: "extract"` on file/vault/dlfs reads; page ranges and a character cap | `extract` |
| `speech` | covia-speech | Speech to text and text to speech over an OpenAI-compatible audio API (a cloud provider, or a local server so audio stays on the machine), or transcription in-process with sherpa-onnx (`engine: "local"`); `transcribe` doubles as a messaging `mediaOperation`, `speak` stores Ogg/Opus voice notes | `transcribe`, `speak`, `say` (audio returned inline), `engines`, `prepare`, `listen`, `hear` |
| `claudecode` | covia-claude-code | Drives the Claude Code CLI in venue-authorised project directories: one-shot runs and long-lived resumable sessions over a bounded warm-process pool | `run`, `session`, `sessions`, `stop`, `projects`, `create`, `delete` |
| `kubernetes` | covia-kubernetes | Workloads on operator-declared Kubernetes clusters through the official client, for agents: kubectl-style kind names, kubectl's list table, server-side apply, logs from a pod or a workload, scale and rollout restart, waiting on a watch until an object is ready, a survey of what a cluster runs and what is wrong in it, Secrets whose values are generated in the venue | `clusters`, `resources`, `get`, `list`, `logs`, `apply`, `delete`, `secret`, `scale`, `restart`, `wait`, `overview`, `health` |

## API Endpoints

Base path: `/api/v1/`

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/status` | GET | Venue status and health, with `venueVersion`, the venue's schema version, and its `timezone`; `access.{public,userAutoCreate}` states the admission policy truthfully (#255) |
| `/assets/{ref}` | GET | Asset metadata for any ref form; `/content/{ref}` GET returns content (#368); `/assets` POST registers; `/assets/{id}/content` GET/PUT (hash-only, deprecated GET) |
| `/invoke` | POST | Execute an operation — async by default (201 + job record); `?wait=true` blocks up to the 120s cap, `?wait=<ms>` up to that many ms |
| `/run` | POST | Execute an operation and return only its result; the one route for `secret:extract` |
| `/adapters/{name}/operations` | GET | The adapter's local operation names mapped to their full asset metadata |
| `/values/{read,list,slice,inspect,aggregate,count}` | GET | Job-free lattice reads (#177) — synchronous, capability-checked, no job persisted. See `READ_API.md` |
| `/agents`, `/agents/{id}` | GET | Job-free agent listings (#180, #233) |
| `/agents/{id}/sse` | GET | Server-sent live agent run-loop events (#394; owner-level, `?sessionId=` narrows to one session, closes on TERMINATED) — `AGENT_LOOP.md` §2.6 |
| `/schedules` | GET | Job-free listing of the caller's pending scheduled events (#369) |
| `/users`, `/users/{did}`, `/users/{did}/authentications` | GET | Job-free user admin reads (#255) — operator-only except a caller's own DID; 403 (not a broken page) for a signed-in non-operator |
| `/dlfs/drives`, `/dlfs/list` | GET | Job-free DLFS browsing reads (#253) — drive list and one directory's entries; file content itself was already job-free via `/content/dlfs/<drive>/<path>` |
| `/assets?scope=own` | GET | Job-free listing of the caller's own `a/` assets (#382), with each one's metadata on `expand=metadata` (#795); default `/assets` is the venue catalog |
| `/assets?kind=` | GET | Restricts the catalog listing to `operation` (assets carrying an `operation`) or `data` (those that do not). The listing is filtered before it is paged, so `offset` counts filtered entries and `total` is the filtered size |
| `/jobs` | GET | Caller's jobs as a paged `{items, total, offset, limit}` envelope (#229) |
| `/jobs/{id}` | GET | Job status. Proofs ride the `X-Covia-Ucans` header on body-less reads (federated observation) |
| `/jobs/{id}` | POST | Message delivery to a running job (202/403/404/409) |
| `/jobs/{id}/{cancel,pause,resume,delete}` | PUT | Lifecycle control (pause/resume are adapter opt-in → 409 otherwise, and 503 while the job's adapter is not running; delete cancels an unfinished job first) |
| `/jobs/{id}/sse` | GET | Server-sent job updates (closes on terminal) |
| `/.well-known/did.json` | GET | Venue DID document (#167) |
| `/.well-known/oauth-authorization-server` | GET | OAuth 2.1 AS metadata (RFC 8414) when `auth.oauth.provider` is enabled |
| `/oauth/{authorize,token,revoke}` | — | OAuth 2.1 authorization server: code+PKCE flow issuing venue bearers (`auth.oauth.provider`) |
| `/auth/connect/{provider}/callback` | GET | OAuth connection callback — the provider redirects the user here after approval; it hands the browser a one-time completion code for `oauth:complete` (`adapters.oauth`; not `/api/v1`) |

MCP endpoint at `/mcp`, reached with a venue bearer or an access token with an MCP entry (`ACCESS_TOKENS.md`); A2A is opt-in with an `a2a` config block.

### A2A Surfaces

Covia exposes both the venue front door and individual hosted agents:

| Surface | Card | JSON-RPC endpoint |
|----------|------|-------------------|
| Venue front door | `GET /.well-known/agent-card.json` | `POST /a2a` |
| Hosted agent | `GET /a2a/<ownerDID>/g/<agentId>/.well-known/agent-card.json` | `POST /a2a/<ownerDID>/g/<agentId>` |

The front door invokes `a2a.defaultChatOp` for a fresh `SendMessage`. A
per-agent `SendMessage` invokes `agent:request`, which an agent takes only when
its config sets `acceptTasks: true` (`AGENT_TASKS.md` §2); the resulting
Covia task Job is the A2A Task, and its session is the A2A `contextId`. `GetTask`,
`CancelTask`, `SubscribeToTask` and a `taskId` continuation on the same
per-agent endpoint reach only the asker's own tasks for that agent, which for
an access token are those the token started and those its caps let it read;
anything else is refused alike
(`A2A.AGENT_TASK_NOT_FOUND`).

Per-agent exposure is private by default. Whoever may ask the agent may use
its endpoint: the owner, a caller the agent's `config.accepts` admits
(`"anyone"` includes anonymous callers), or one presenting an `agent/request`
UCAN — the same check as every other way of asking an agent. Each request is
the asker's own, and the agent serves it as itself, its tool calls under its
own `config.caps` and an external agent's backend with its controller's
authority, so an owner who wants a narrower public face publishes a
dedicated agent. Agent config `a2a: {public: true}` publishes the card and
admits nobody. Anonymous callers ask as the venue's public principal, so
the target's admission policy can authorise the action. The bound A2A
endpoint does not require generic `invoke` authority.
Anonymous denials are existence-hiding 404s; authenticated callers without
standing receive 403. A2A introduces no new authority.

Detailed addressing, publication, identifier mapping and access semantics are
in [`A2A_AGENTS.md`](A2A_AGENTS.md), the implementation companion to
COG-14. Operator configuration and a minimal request example are in
[`CONFIG.md`](CONFIG.md#a2a-protocol); the non-owner authority model
is in [`A2A_INTERACTION_AUTHORITY.md`](A2A_INTERACTION_AUTHORITY.md).
