# UCAN Design — Lattice-Native Capabilities for Covia

Design for User Controlled Authorisation Networks (UCAN) in Covia, using lattice data structures instead of IPLD/DAG-CBOR.

**Status:** in use. See section 6 for what is built and what is not.

---

## 1. Principles

1. **Consistent with UCAN spec.** Same conceptual model: issuer/audience, attenuated capabilities, delegation chains, cryptographic signatures. Where Covia diverges from the UCAN spec, it is because the encoding uses CAD3/lattice rather than IPLD/DAG-CBOR — not because the authorisation model differs.

2. **Lattice-native.** UCANs are first-class lattice values, stored as content-addressable data in `/a/`. The CAD3 form is canonical — its value hash is the UCAN's identifier — and UCANs merge, replicate, and verify like any other lattice data. For interoperable *transport* (HTTP grant envelopes, empty-`att` authentication credentials, cross-venue relay) the standard JWT encoding is used (§4.3); the two encodings carry the same token format while the transport channel fixes its role.

3. **Self-contained.** A UCAN plus its proof chain is sufficient for verification. No callbacks, no token servers, no online authority. This is critical for federated execution where the verifying venue may have no relationship with the issuer.

4. **Attenuation only.** Delegation can only narrow capabilities — never widen. Each link in the chain must be equal or more restrictive than its parent in both resource scope and command scope.

5. **DID-native.** Resource URIs are DID URLs. The DID identifies the authority (user), the path scopes into their lattice namespace. This aligns naturally with Covia's per-user namespace model.

6. **Policy is Covia's, decided at one seam.** convex-core validates token structure, signatures and chains and treats resources as opaque; Covia gives resources their meaning and enforces granting where tokens are produced (§4.1). Each policy decision is one Engine method (`Engine.crossUserAllows`, `Engine.requireAuthority`) that composes venue configuration and delegates to the static, configuration-free matching in `CapabilityChecker`, so call sites stay a single line.

---

## 2. UCAN Structure

A UCAN is a CVM map with the following fields:

```
{
  iss: "did:key:zAlice..."              ; Issuer DID — signs this token
  aud: "did:key:zBob...:g:helper"       ; Audience principal DID — receives the capability
  att: [                                ; Attenuations — array of capabilities
    { with: "did:key:zAlice.../w/", can: "crud/read" }
  ]
  exp: 1719500000                       ; Expiry — Unix timestamp
  nbf: 1719400000                       ; Not Before — Unix timestamp (optional)
  nnc: "a1b2c3d4e5"                     ; Nonce — replay prevention (optional)
  fct: [{ grid-version: "1.0" }]        ; Facts — signed assertions (optional)
  prf: [<hash1>, <hash2>]              ; Proof chain — CAD3 hashes of parent UCANs
  sig: 0xdeadbeef...                    ; Ed25519 signature over CAD3 hash of content
}
```

### 2.1 Field Semantics

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `iss` | AString (DID) | Yes | Issuer. The DID of the principal signing this UCAN. Resolves to an Ed25519 public key for signature verification. |
| `aud` | AString (DID/DID URL) | Yes | Audience. The DID (or DID URL for agent-scoped grants) of the intended recipient. |
| `att` | AVector of maps | Yes | Attenuations. Each entry is a `{with, can}` capability pair, optionally with `nb` constraints. |
| `exp` | CVMLong or null | Yes | Expiry. Unix timestamp in seconds, or explicit null for no expiry (Convex #678). The key must be present — an absent `exp` is malformed; `0` is expired, not permanent. |
| `nbf` | CVMLong | No | Not Before. Token is invalid before this time. Omit for immediate validity. |
| `nnc` | AString | No | Nonce. Unique value for replay prevention. |
| `fct` | AVector of maps | No | Facts. Additional signed metadata (grid version, venue context, etc.). |
| `prf` | AVector of Hash | Yes | Proof chain. CAD3 hashes referencing parent UCANs stored in `/a/`. Empty vector for root grants. |
| `sig` | Blob | Yes | Ed25519 signature over the CAD3 value hash of all fields except `sig`. |

### 2.2 Encoding: CAD3 Instead of DAG-CBOR

Standard UCAN uses DAG-CBOR (IPLD) for canonical encoding and DAG-JSON for transport. Covia replaces both with **CAD3** — the Convex canonical encoding format:

| UCAN Spec | Covia Equivalent |
|-----------|-----------------|
| DAG-CBOR canonical encoding | CAD3 canonical encoding |
| CID (content identifier) | CAD3 Value Hash (SHA3-256) |
| IPLD schema types | CVM data types (AMap, AVector, AString, CVMLong, Blob) |
| DAG-JSON transport | CVM JSON serialisation |

The mapping is direct because both DAG-CBOR and CAD3 are:
- Deterministic (same data = same encoding = same hash)
- Self-describing (type information in the encoding)
- Content-addressable (hash of encoding = identifier)

### 2.3 Signature

The signature covers the CAD3 value hash of the UCAN content — all fields except `sig` itself. This is computed as:

```
content = { iss, aud, att, exp, nbf, nnc, fct, prf }    ; UCAN without sig
hash    = SHA3-256(CAD3(content))                         ; canonical hash
sig     = Ed25519.sign(issuer_private_key, hash)          ; signature
```

Verification resolves the issuer's DID to an Ed25519 public key and verifies the signature against the same hash.

---

## 3. Capabilities

Each capability is a `{with, can}` pair, optionally with `nb` (constraints).

### Choosing the right boundary

The ability name alone is not an access policy. Identify the principal acting,
the exact resource, the action, and any extra identity or transport restrictions.
The layers below compose; a permission at one layer does not supply another.

| Layer | What it controls | What it does not supply |
|-------|------------------|------------------------|
| Authentication | Which principal entered the venue | Permission to act on another principal's resources |
| Agent/controller authority and `config.caps` | The authority an agent's tool actions may exercise now | A restriction on its configured harness's model calls; those use its controller's authority (§5.4) |
| Presented UCAN proofs | Additional, audience-bound authority within valid proof chains | Escape from access-token or callable caps |
| Access-token / callable caps | Narrowing of the issuer's authority, read at each action | New independent authority or the human's presence in person |
| `invoke` | Generic lookup and execution of an operation reference | Resource permission, or an execution gate on directly bound tools and framework calls |
| Domain ability / CRUD | The particular action on its actual resource | Granting rights, or exemption from identity-bound restrictions |
| `grant/<ability>` | Venue-signed issuance over a resource (§4.1) | Exercising the granted ability; held-key signing has its own authority |
| `nb.gate` / `nb.url` | Conditions on the grant carrying them | A global deny rule; another covering unconditional grant can authorise. A requirement on the resource itself is a rule |
| Rules ([RULES.md](RULES.md)) | Requirements the owner of a resource places on every use of it but their own direct use, whatever grant let the request in | Authority: a rule is asked only of a use that grants and narrowing already allow |
| `accepts` / callable gate | Admission to ask an agent or enter a callable | Transfer of the asker's authority to the agent, or permission to inspect/manage it |
| Skills, tool declarations and model facets | What is offered to a model, and how its context/inference is assembled | Resource grants or a sandbox for the configured harness |

An empty caps list supplies no rights; it does not prohibit pure bound tools,
or erase independently presented grants. An agent omitted/null `caps` becomes
an empty list; explicit `"unrestricted"` removes that agent's narrowing.
Unrestricted means its controller's authority, not arbitrary authority over
unrelated principals.
Read [AUTHORITY.md](AUTHORITY.md) for controller chains and the additional
authority a controller holds over its agents' namespaces.

For a model policy, distinguish a model's descriptive capabilities (tool
calling, supported content and options) from these access capabilities.
There is no built-in `model/use`, `llm/invoke` or `http/get` ability. See
[MODELS.md, Policy boundaries](MODELS.md#policy-boundaries) for where a model
restriction actually takes effect.

### 3.1 Resources (`with`)

Resources are **DID URLs** — the DID identifies the authority (user/owner), the path scopes into their lattice namespace:

| Resource URI | Scope |
|-------------|-------|
| `did:key:zAlice...` | Everything in Alice's namespace |
| `did:key:zAlice.../w/` | All workspace data |
| `did:key:zAlice.../w/projects/foo` | Specific workspace key |
| `did:key:zAlice.../o/` | All operations |
| `did:key:zAlice.../g/helper` | Specific agent |
| `did:key:zAlice.../g/helper/sessions/<sid>` | Talking to that agent within one session (`agent/request`, `agent/message`); admission there follows the session's own `accepts` ([AGENT_SESSIONS.md](AGENT_SESSIONS.md#44-session-settings)) |
| `did:key:zAlice.../s/api-key` | Specific secret |
| `did:key:zAlice.../config/timezone` | One of Alice's settings (`user/config`); `.../config` for all of them. A name, not a path: no path reaches a user's settings |
| `did:key:zAlice.../x/oauth/google` | Alice's connected Google account (`x/oauth/` for all of them) |
| `did:key:zAlice.../x/crypto/keys/z6Mk...` | A key in Alice's keyring (`x/crypto/keys/` for all of them) |
| `did:key:zAlice.../dlfs/docs/` | All files on Alice's `docs` DLFS drive |
| `did:key:zAlice.../dlfs/docs/reports/q1.md` | Specific file on that drive |

**Attenuation rule:** A resource URI is a valid attenuation of a parent if it is equal to or a sub-path of the parent. `did:.../w/projects/foo` attenuates `did:.../w/`.

**DLFS is a DID-scoped namespace.** A grant names
`<ownerDID>/dlfs/<drive>[/<path>]`. In a DLFS operation, `drive` can be
`<ownerDID>/<drive>` with the entry named separately in `path`. Bare
`dlfs/<drive>/<path>` and the legacy `dlfs://<drive>/<path>` refer to the
request's own user namespace. Use the full DID-scoped path for a cross-user grant.

Covia checks the caller's authority for the requested action. On a delegated
write, the job records the caller and the venue signs the registry with the
owner's custodial DLFS key. The caller must independently be allowed to read
any supplied `contentRef` or `asset`. See the [filesystem authority boundary](DLFS_ADAPTER.md#authority-boundary)
for the required abilities, creation checks and limits of direct storage access.

This aligns with `DIDURL` from convex-core — the DID is the authority, the path is the namespace scope.

**Canonical vs. shorthand.** A canonical `with` is absolute (owner-named) as above. A **bare** lattice path is shorthand, resolved in a namespace the context supplies, as [GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md) §3.2 sets out for every name. That namespace is only where the name is resolved, and need not be the authority using it: an agent's `n/` is in the agent's own namespace, whatever its controller's authority. A leading slash changes nothing, and a capability is stored without one. A `with` naming a user of this venue in short form (`u:bob/w/notes`) is expanded where the caps arrive, and a grant presented or stored with one covers nothing ([AUTHORITY.md](AUTHORITY.md#where-names-resolve)).

- **Agent caps (config scopes)**: a bare `w/projects/foo` is in the namespace the request acts in, an agent's owner's; enforcement canonicalises it to `<ownerDID>/w/projects/foo` before matching, so bare and DID-URL grants compare identically. The same applies to bare `dlfs/<drive>/…` paths. A bare `n/…` names the agent's own notes, `<ownerDID>/g/<id>/n/…`, as `n/` does in any path it uses (`CapabilityChecker.inAgent`). An agent's own DID is named explicitly (`<ownerDID>:g:<id>/x/crypto/keys/`).
- **Signed UCAN tokens**: a bare `with` means the **token issuer's own** namespace, resolved at evaluation against the token's signed `iss` (`CapabilityChecker.normaliseProofs`, applied inside `proofsCover` recursively per chain hop — a bare path in a re-delegation binds to the re-delegator). A self-sovereign owner can therefore sign bare paths naturally; they can never be reinterpreted against the presenter or the target.
- **Venue issuance** (`ucan:issue`): the venue signs, so its `iss` is not the caller — bare paths are absolutised to the namespace the request acts in before signing (§4.1). Tokens minted by the venue always carry the canonical form.

Only `file://…` resources are scheme-qualified (host-filesystem, not DID-scoped) and are left unchanged; scheme forms are not issuable.

### 3.2 Standard capability catalog (`can`)

Venue administration is grouped under `admin/user`, `admin/adapter`,
`admin/venue` and `admin/sudo`. [ADMIN.md](ADMIN.md) owns the privileged-operation
inventory, resource scopes, exceptions and migration; MCP management retains
its separate abilities. The former user, adapter and venue administration
abilities are not compatibility aliases. Ordinary family grants do not cover
the new admin abilities; the normal resource and prefix matching rules apply.

The normative standard capability catalog is COG-13 (`docs/protocol/cogs/COG-013.md`
in covia-docs). This is its implementation companion. `covia.api.Abilities`
provides their shared code constants; subsystem documents define each operation's
resource and required abilities. New standard abilities must be added to both catalogs.
Modules may define additional abilities and document them in their own contract.
Use domain abilities for domain actions; CRUD is access to raw values and files,
not a substitute for lifecycle or interaction authority.

Abilities follow UCAN's slash-delimited convention with no leading slash. `*` is the top ability that proves everything. Shorter abilities prove longer ones (prefix hierarchy):

| Ability | Proves | Meaning |
|---------|--------|---------|
| `*` | everything | Full delegation |
| `crud` | `crud/read`, `crud/write`, `crud/delete` | Raw data operations; no Job API authority |
| `crud/read` | — | Read data |
| `crud/write` | — | Write data |
| `crud/delete` | — | Delete data |
| `job` | every `job/*` | All Job API rights on the named Job or collection |
| `job/read` | - | Read a Job's externally visible record/result and subscribe to updates; list/count when granted on `j/` |
| `job/manage` | - | Cancel, pause, resume or delete a Job; acknowledgements disclose no record |
| `job/message` | - | Deliver input to an existing Job, without granting the Job new execution authority |
| `invoke` | — | Look up and run an operation from an authorised location; no resource authority is implied |
| `agent` | every `agent/*` | All agent operations |
| `agent/create` | — | Create a new agent |
| `agent/request` | — | Submit a request task to an agent |
| `agent/message` | — | Send message to agent session |
| `agent/fork` | — | Fork an agent |
| `agent/write` | — | Update or administer an existing agent |
| `admin/agent` | — | Run an agent's tool calls directly, with no model between (`agent:step`); no `agent` grant or admission to talk covers it |
| `skill/load` | — | Admit a skill outside an agent's advertised skill surface as trusted instructions |
| `tool/load` | — | Add an operation outside an agent's declared/advertised tool surface |
| `asset` | every `asset/*` | All asset operations |
| `asset/store` | — | Create an asset in `<ownerDID>/a/`; requires the collection, not a particular hash |
| `asset/read` | — | Get / list content-addressed assets |
| `admin/venue/restart` | — | Restart a standalone venue process or hand off to a successor jar |
| `admin/venue/gc` | — | Garbage-collect the venue's Etch store online (`<venueDID>/store`) |
| `admin/venue/compact` | — | Reserved for compacting the venue's store (`<venueDID>/store`); no operation checks it yet |
| `outbound` | every `outbound/*` | Ordinary outbound transports on `<ownerDID>/outbound`: HTTP and WebSockets |
| `outbound/http` | every `outbound/http/*` | HTTP requests; method leaves `get`, `post`, `put`, `patch`, `delete`, `head`, `options`, with destination constraints in `nb.url` ([OUTBOUND.md](OUTBOUND.md)) |
| `outbound/websocket` | — | Open a WebSocket and send on it, with destination constraints in `nb.url`, a `wss` address ([OUTBOUND.md](OUTBOUND.md)) |
| `admin/outbound/bypass` | — | Have the venue dial any HTTP, WebSocket, MCP, A2A, model, Convex peer or venue target, unchecked by its outbound guard (`<venueDID>/outbound`); ordinary `outbound` permission remains required |
| `secret/use` | — | Use a secret's value in an operation without seeing it; bindable to a destination with `nb.url` |
| `secret/extract` | — | Reveal an owned secret through a direct owner call |
| `oauth` | every `oauth/*` | All connected-account operations |
| `oauth/use` | — | Send a connected account's token in a request without seeing it; bindable to a destination with `nb.url` |
| `oauth/connect` | — | Connect an account: start a connect, and complete one the provider approved, for the account that started it |
| `oauth/disconnect` | — | Disconnect an account, revoking its grant at the provider |
| `key` | every `key/*` | All use of held keys and phrases (`<did>/x/crypto/keys/<key>`, `<did>/x/crypto/mnemonics/<id>`; [HELD_KEYS.md](./HELD_KEYS.md)) |
| `key/add` | — | Put a key or phrase into a keyring, or generate or derive one there |
| `key/remove` | — | Remove a key or phrase from a keyring |
| `key/sign` | every `key/sign/*` | Sign anything with a held key |
| `key/sign/grant` | — | Sign UCAN grants with it (`ucan:issue`) |
| `key/sign/convex` | — | Sign Convex transactions with it (`convex:transact`) |
| `key/sign/raw` | — | Sign content the caller chooses (`crypto:sign`, `crypto:jwt-sign`), which can produce any other signature |
| `key/decrypt` | — | Decrypt with a held key (`crypto:decrypt`) |
| `key/derive` | — | Derive keys from a held phrase into its holder's keyring (`crypto:derive-key`) |
| `secret/write` | - | Store or update a secret (`<owner>/s/<name>`) |
| `mcp/manage` | - | Manage MCP server and tool connections (`<venue>/v/mcp`) |
| `mcp/token` | - | Create, update or delete an access token accepted at MCP alone, through the MCP token operations (`<owner>/x/token/<name>`) |
| `admin/token` | Every `admin/token/…` | Work on access tokens directly, whatever access points they carry (`<owner>/x/token/<name>`) |
| `admin/token/<access point>` | - | Work directly on access tokens that carry that access point, such as `admin/token/mcp`; a token carrying several needs each leaf, and fetching a kept bearer also needs the token's source authority |
| `callable/call` | - | Call a callable without passing its gate (`<owner>/x/callable/<name>`; [CALLABLES.md](./CALLABLES.md)) |
| `callable/manage` | - | Create, change or delete a callable (`<owner>/x/callable/<name>`); changing one also needs its source authority |
| `rule/manage` | - | Create, change or delete a rule (`<owner>/x/rule/<name>`; [RULES.md](./RULES.md)). Also needs the owner acting directly |
| `websocket/manage` | - | Open or close a WebSocket the venue keeps (`<owner>/x/websocket/<name>`); `crud/read` on it lists it and reads its messages ([adapters/WEBSOCKET.md](adapters/WEBSOCKET.md)) |
| `websocket/send` | - | Send on a WebSocket the venue keeps, with the sender's own `outbound/websocket` for its address |
| `schedule/manage` | - | Cancel or trigger a scheduled event (`<owner>/x/schedule/<id>`); `crud/read` on it lists it ([GRID_SCHEDULER.md](GRID_SCHEDULER.md) §5) |
| `hitl/request` | - | Deliver a human-in-the-loop question to another user's inbox; asking within one's own user family needs no capability |
| `user/config` | - | Change a user's settings (`user:update-config`, `user:set-config`) on `<did>/config`, or one setting on `<did>/config/<setting>`; a user holds it for their own ([GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md#user-config-record)) |
| `admin/user/create` | - | Create an account |
| `admin/user/delete` | - | Delete an account |
| `admin/user/read` | - | Read account information |
| `admin/sudo` | - | Act as the user, with the user's whole authority (`user:sudo`) |
| `admin/user/export` | - | Export a user's stored state |
| `admin/user/import` | - | Import stored state into an empty account |
| `admin/user/authentication-add` | - | Add a sign-in key to another account, so its holder can sign in as that account |
| `admin/user/authentication-revoke` | - | Revoke another account's sign-in key |
| `admin/user/config` | - | Change any account's settings |
| `admin/adapter/read` | - | List venue adapters and modules (`<venue>/adapters`) |
| `admin/adapter/manage` | - | Manage venue adapters and modules (`<venue>/adapters`) |
| `identity/read` | - | A local agent may look up [private owner notes](IDENTITY_NOTES.md) on `x/identity/token/<name>` or `x/identity/agent/<id>`. Only the owner acting directly can edit them. |
| `social/room/create` | - | Create a [local room](adapters/SOCIAL.md) on `x/social/room` in the creator's account |
| `social/room/post` | - | Post on `x/social/room/<id>` in the owner's account. Reading and waiting use `crud/read` there. |
| `admin/social/room` | - | Update or delete `x/social/room/<id>` as the room owner |
| `social/public/room/read` | - | Read and wait in a [joined public room](adapters/SOCIAL.md#agent-operations-in-joined-public-rooms). Requires an exact agent grant on `x/social/public/room/<id>`. |
| `social/public/room/post` | - | Post and reply as the hosted agent. Requires an exact agent grant on `x/social/public/room/<id>`. |
| `notify/read` | - | Read the account feed (`x/notify/feed`, with its agents' beneath it), principal inbox (`x/notify/inbox`) or presenting token's inbox (`x/notify/client`). Each requires a grant on that resource. |
| `notify/subscribe` | - | Change subscriptions on the selected inbox, with read access to that inbox and the source. |
| `notify/update` | - | Mark read or archive on the selected inbox, with read access. |
| `notify/publish` | - | Publish, send to oneself or withdraw as the account principal on `x/notify/feed`. An agent telling its own owner needs no capability. With feed read, inspect its history and recipients. See [Notifications](AGENT_NOTIFICATIONS.md). |
| `admin/execute` | Every `admin/execute/…` | Run code in the venue process; runtime-specific leaves and resources are defined by their modules |
| `p2p/read` | - | Inspect the venue's P2P node (`<venue>/p2p`). Authenticated callers can also read a connected peer's [public Social directory](adapters/SOCIAL.md#public-directories). |
| `p2p/manage` | - | Connect the venue's P2P node (`<venue>/p2p`) |
| `p2p/saved/read` | - | List the acting principal's saved nodes and labels (`<account DID>/x/p2p`) |
| `p2p/saved/save` | - | Save a node and replace or clear its local name (`<account DID>/x/p2p`) |
| `p2p/saved/forget` | - | Remove a saved node and its local name (`<account DID>/x/p2p`) |
| `convex-peer/read` | - | Inspect the embedded consensus peer (`<venue>/convex-peer`) |
| `convex-peer/manage` | - | Start or stop the configured temporary network, including discarding its ledger (`<venue>/convex-peer`) |
| `tailscale/read` | - | Read the venue host's Tailscale daemon (`<venue>/tailscale`) |
| `grant/<ability>` | Narrower grants within that ability | Issue a grant at a granting surface; distinct from exercising the ability (COG-17) |

To pass on part of a grant you hold, sign a narrower grant with your own key
and attach yours as proof. Venue-signed issuance needs granting authority as
defined in §4.1; an agent may issue within its controller's authority when its
scope includes `grant/<ability>`. Held-key issuance instead needs
`key/sign/grant` and grants only resources rooted in that key. Supplying `prf`
to `ucan:issue` is reserved to the direct venue, passing on grants made to it.
A signed UCAN cannot be withdrawn before it expires; revocable access tokens
are a different mechanism ([ACCESS_TOKENS.md](ACCESS_TOKENS.md)).

**Attenuation rule:** An ability is a valid attenuation of a parent if it is
equal to it or extends it at a `/` boundary. `crud/read` attenuates `crud`,
but `crudely/read` does not. `*` proves any ability. A family grant is `crud`,
`agent`, `admin` or `grant`, not a glob such as `crud/*`. Sibling leaves do
not imply one another: `job/manage` does not grant `job/read`, and
`secret/write` does not grant `secret/use`. A parent includes future leaves;
prefer exact leaves when that additional authority is unwanted.

#### Module abilities

These extend the standard catalog. `U` is the resource owner's DID and `V`
the venue's DID. Bare resources resolve in the request's namespace; a module
being installed or a tool being advertised grants no resource authority.

| Module | Abilities | Resource and contract |
|--------|-----------|-----------------------|
| SQL | `sql/query`, `sql/execute` | `U/sql/<db>`; query and mutation are separate siblings. Operator-registered JDBC databases are shared across callers despite the caller-scoped check; `readOnly` and database credentials impose additional limits. [Configuration](CONFIG.md#venue-modules) |
| Telegram | `telegram/send`, `telegram/call`, `telegram/manage` | `U/telegram/<bot>`; `call` also covers downloading media. Management covers creation/deletion and which bots are listed. [Configuration](CONFIG.md#telegram-bots-covia-telegram) |
| Discord | `discord/send`, `discord/call`, `discord/manage` | `U/discord/<bot>`; raw REST calls need `call`. [Configuration](CONFIG.md#discord-bots-covia-discord) |
| WhatsApp | `whatsapp/send`, `whatsapp/download`, `whatsapp/manage` | `U/whatsapp/<binding>`. [Configuration](CONFIG.md#whatsapp-and-slack-text-messaging) |
| Slack | `slack/send`, `slack/manage` | `U/slack/<binding>`. [Configuration](CONFIG.md#whatsapp-and-slack-text-messaging) |
| Claude Code | `claudecode/run`, `claudecode/manage` | Run/session access: `U/claudecode/<project>`. Project creation/deletion: `V/claudecode/projects`. The CLI's work also depends on the project's configured permissions. [Configuration](CONFIG.md#claude-code-covia-claude-code) |
| Kubernetes | `kubernetes/read`, `kubernetes/write` | `U/kubernetes/<cluster>/<namespace>` for namespaced objects, `U/kubernetes/<cluster>` for cluster-wide ones (covering every namespace). Each request also needs outbound HTTP authority for the API server; a cluster's `namespaces` allow-list and the venue's own cluster credentials bound every grant. [Configuration](CONFIG.md#kubernetes-covia-kubernetes) |
| Python | `admin/execute/python` | `V/python/operations/<id>`; in-process code execution is venue authority. [Contract](adapters/PYTHON.md) |

Documents, speech and SonnyLabs introduce no separate ability family. They
use the common invocation boundary and the resource checks for the files,
secrets, network targets and output storage they use. Speech's live dictation
is identity-bound, not a delegable resource ([AUTHORITY.md](AUTHORITY.md#state-within-one-interaction)).

**Time bounds are not attenuation.** Resource and ability scope narrow structurally through a chain; time bounds deliberately do not. Each link carries its own `exp`/`nbf` on its own timescale, and validation requires every link to be valid at evaluation time — UCAN 1.0 execution-time semantics ("proofs MAY have different validity periods, but MUST all be valid at execution-time"), adopted in preference to the v0.10.0 §6.1 containment rule that required a delegation's window to fit inside its proofs' (do not "fix" validation back to that). A chain is therefore usable in the window [latest `nbf`, earliest finite `exp`] across its links; a link with `exp: null` never expires, but the chain still stops when any other link does. The one place temporal containment *does* apply is at granting surfaces: authority minted under an enabling right must not outlive that right (§4.1), because the right is consumed at issuance and is not part of the minted token's chain — use-time validation can never see it.

### 3.3 Constraints (`nb`)

Optional per-capability constraints as a map (implemented examples):

```
{ with: "did:.../w/", can: "crud/write", nb: { gate: "v/ops/policy/check-write" } }
{ with: "did:.../s/model-key", can: "secret/use", nb: { url: "https://api.example/v1" } }
```

Constraint semantics are application-defined. Convex verifies the signed
delegation structure and supplies each complete root-to-leaf capability path;
Covia interprets the constraints on the selected path. A malformed or unknown
constraint fails closed — it never becomes an unconditional grant. `gate` and
`url` are the only constraints implemented today, and a grant carrying both
applies only when both hold. Names such as `maxSize`, `rateLimit`, `model` or
`maxTokens` are not built-in caveats; an operation gate must enforce such a rule.

#### Capability gates (`nb.gate`) — covia#216

The first `nb` constraint is the **gate**: a reference to an operation that
decides, per invocation, whether the capability applies.

```
{ with: "o/glassbox/pay-invoice", can: "invoke",
  nb: { gate: "v/ops/glassbox/pay-gate" } }
```

The gate op is invoked with the use being authorised and the request making
it ([the gate's input](#the-gates-input)); the capability applies **iff the
gate op succeeds**. Arbitrary policy — a three-line checker, an orchestration,
a lattice lookup against per-caller limits — without a policy language: the
gate is an ordinary auditable, content-addressed operation. Test gates ship
in the test adapter: `v/test/ops/allowgate`, `v/test/ops/denygate`, and
`v/test/ops/amountgate` (passes iff `input.amount <= 2000` — the canonical
argument-conditional example).

A capability may give its gate settings as `nb.args`, an object, which the
gate receives in its input beneath what the venue tells it, as an operation's
defaults are:

```
{ with: "x/token", can: "admin/token",
  nb: { gate: "v/ops/rule/gates/owner", args: { present: "direct" } } }
```

`args` with no `gate` makes the capability malformed.

##### The gate's input

One shape for every gate, wherever it sits: on a grant, on a callable
([CALLABLES.md](CALLABLES.md#the-gates-input)) or on a rule
([RULES.md](RULES.md)). It is Covia's form of the question a Convex trust
monitor is asked: may this subject do this action to this object?

```
{
  operation:    <the operation being invoked, as its caller named it>,
  input:        <its input>,
  caller:       <DID of the principal that acted>,
  with:         <the resource the check is on, in full form>,
  can:          <the ability the check is for>,
  destination?: <where the use sends a value, when it sends one>,
  request: {
    authority:  <DID of the principal whose authority applies>,
    caller?:    <DID that called into that authority: a callable's caller, a delegate under admin/sudo>,
    origin?:    <DID the request authenticated as where it entered the venue>,
    entry?:     "direct" | "auth" | "token" | <another adapter's name>,
    inPerson?:  true,
    direct?:    true,
    narrowed?:  true,
    tokens?:    [ "<ownerDID>/x/token/<name>", ... ],
    callable?:  "<ownerDID>/x/callable/<name>"
  }
}
```

- **`with` and `can`** name the right being checked, so a gate rules on the
  act and not only on the name of the operation that asked. An operation that
  checks several rights asks the gate once for each.
- **`request`** is the request in [AUTHORITY.md](AUTHORITY.md)'s terms.
  `authority`, `caller` and `origin` are its three principals, each present
  when the request has one. `entry` says how it started: `direct` for trusted
  code in process, else the adapter that wrote its first route record, such as
  `auth` for a door that authenticated its principal or `token` for an access
  token ([AUTHORITY.md, Provenance](AUTHORITY.md#provenance)); work the venue
  starts itself has none.
- **`narrowed`** is true when an access token or a callable narrows the
  request. `tokens` and `callable` then name the ones that belong to the
  owner of the resource being checked, by path. Another principal's are
  counted by `narrowed` alone, so a gate never learns the names of tokens
  that are not its resource's owner's.
- **`inPerson`** is true when the request's `authority` is a user present in
  person ([VENUE_AUTHORITY.md](VENUE_AUTHORITY.md#how-it-works-today), "In
  person"). A gate reads it and never works it out from `authority`, `caller`
  and `origin`: an agent the user handed the request to, calling a callable
  of the user's, has that user as `authority` and `origin` and is not the
  user.
- **`direct`** is true when that user acts directly: in person, with no
  access token, callable or caps narrowing the request, and nothing having
  carried it. It is the request [a rule](RULES.md#decisions) does not bind
  its owner by, so a gate that must tell a user from one of their access
  tokens reads it.
- **`caller` and `origin` are always given in full**, whoever owns the gate:
  a provider's gate is told who called and whom the request first
  authenticated as, through however many callables it came, as a Convex trust
  monitor is told its subject.
- **The venue fills every field above.** Nothing in them comes from the
  request's content or from `nb.args`, so a gate may rely on them. A gate's
  settings, from `nb.args` or its operation's defaults, are its other fields.

When a gate is an orchestration that relies on step output schemas, set
`operation.strict: true` on the orchestration. Strict orchestration resolves
each step's operation definition before invoking it and requires read
authority over that metadata in addition to `invoke`
([GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md) §4.6); an unreadable or
unresolvable definition, or a schema violation, fails the orchestration and
therefore the gate. Operations that declare no output schema impose no output
constraint.

Semantics (see `CapabilityChecker.allows` and `JobManager.evaluateGate`):

- **Ungated alternatives win first**: a covering local grant without a gate,
  or a complete delegated proof path without gates, authorises outright.
  An ungated leaf does not erase a gate on its parent.
- **Bound to the grantor**: a bare gate reference means the grantor's
  operation, as a bare `with` does: in a token it binds to that link's issuer
  (`o/gate` → `<iss>/o/gate`, per hop), in an agent's `config.caps` to its
  owner. Venue catalog (`v/…`), content-hash and DID-URL references are
  absolute. A bare gate in a link that cannot be rewritten (a JWT-string
  parent) names no one's gate and fails closed. The presenter cannot
  substitute its own.
- **Named, not read**: naming a gate is consent to run it as a gate check.
  Its definition is resolved without a read check, so a grantor's private gate
  works for a presenter who cannot read it.
- **Fail-closed, always**: gate op fails → denied with the gate's reason;
  gate unresolvable, times out (30s), no evaluator in scope, or an unknown /
  malformed constraint → denied. Never fail-open. The one question asked
  before an invocation's input exists, whether a callable's path resolves for
  a request, counts a gated grant as covering; the call itself runs the gate
  ([CALLABLES.md](CALLABLES.md#invoking-a-callable-by-its-path)).
- **Execution authority**: the gate runs under a constrained derivative of
  the caller: the caller's ordinary ungated scope plus a synthetic right to
  invoke the gate itself, but no presented UCAN proofs. Nested gated grants
  are disabled structurally by the gate-evaluation flag. A transient Job wrapper
  carries execution context but creates no durable Job record.
- **Delegation paths**: every gate from root through leaf must pass. Distinct
  proof paths are alternatives; the first fully accepted path authorises.
  A repeated gate reference is evaluated once for one decision, whose
  use is the same throughout. Path collection is provided by
  Convex-Dev/convex#643.

#### Destinations (`nb.url`)

A grant of `secret/use` may name where the value may go:

```
{ with: "did:key:zAlice.../s/FOO", can: "secret/use",
  nb: { url: "https://safe.com/api" } }
```

The API boundary normalises the destination before checking authority, and the
adapter sends that same normalised URL. Normalisation decodes unreserved path
characters before removing `.` and `..` segments, including `%2e` spellings.
For example, `/api/../admin` is checked and sent as `/admin`, so a grant for
`/api` does not cover it. Encoded path separators, backslashes, nested percent
encoding and ambiguous dot parameters are refused; paths cannot traverse above
the URL root. Queries and fragments do not participate in path normalisation.
Inline URL secrets are checked again against the fully substituted URL before
sending; a template match alone cannot authorise a different resolved path.
The caveat prefix uses the same normal form. The matcher also normalises
defensively for callers outside the HTTP API.

The URL is supplied by the action being authorised, not inferred from `with`.
Secret and OAuth uses supply their destination; outbound HTTP checks supply the
actual transmitted URL and method ([OUTBOUND.md](OUTBOUND.md)). An origin-only
caveat accepts protocol-generated encoded identifiers; path-bound caveats
remain strict about ambiguous encodings. Job API checks supply the
hosting venue's canonical base URL, allowing a Job grant to be host-bound
([JOBS.md](JOBS.md#remote-authority-and-host-binding)). An action that supplies
no URL cannot use a URL-constrained grant; `nb.url` is not a universal venue
selector or a way to scope arbitrary operations by their transport URL.

The adapter about to send the secret supplies that request URL, and the
capability applies iff that URL falls under the prefix: the same scheme, host
and effective port, and a path equal to the caveat's or below it at a `/`
boundary (a caveat path ending in `/` covers everything under it; query and
fragment never matter). A use that supplies no destination, such as signing
with a stored seed, never satisfies a `url` caveat. On a delegation path every
link's `url` must cover the use, so a re-delegation can never widen it. Before
following each redirect, the HTTP adapter rechecks `secret/use` or `oauth/use`
for every retained credential header against the normalised next destination.
A denial fails the job before sending that hop. Cross-origin redirects strip
credential headers and their references; returning to the original origin does
not restore them. Literal caller-supplied headers have no grant to recheck.
Requests using inline URL secrets remain bound to those secrets' grants for
the entire redirect chain, even when a redirect removes the value from the URL;
this avoids guessing how a server may have re-encoded the credential.

### 3.4 Risk Hierarchy

| Capability | Risk |
|-----------|------|
| `{with: "did:.../o/", can: "crud/read"}` | Low — inspecting available operations |
| `{with: "did:.../w/key", can: "crud/read"}` | Medium — reading specific data |
| `{with: "did:.../o/op", can: "invoke"}` | Medium — consumes compute |
| `{with: "did:.../w/", can: "crud/write"}` | High — mutating workspace |
| `{with: "did:.../s/key", can: "secret/use", nb: {url: "https://api.example/"}}` | High — the value is sent, unseen, to that destination only |
| `{with: "did:.../s/key", can: "secret/extract"}` | Highest — reveals plaintext credentials |
| `{with: "did:...", can: "*"}` | Maximum — full delegation |

---

## 4. Token Lifecycle

### 4.1 Issuing

A caller has the venue create and sign a UCAN token with `ucan:issue`:

```json
ucan:issue {
  aud: "did:key:zBob...",
  att: [{ with: "/w/", can: "crud/read" }],
  exp: 1735689600
}
```

`exp` may be explicitly `null` to request a non-expiring UCAN. For tolerant API
input, `ucan:issue` also treats an omitted `exp` as null. Either form mints a
genuinely non-expiring token: the emitted UCAN carries an explicit `exp: null`
per UCAN v0.10.0 (Convex #678), in the Convex UCAN JWT profile (`ucv` claim +
`typ` header — required for the token to parse from 0.8.11 on). A non-expiring
mint under a granting right requires the enabling right to be non-expiring too
(the §4.1 horizon check evaluates at an unbounded horizon).

Venues always emit `ucv: "0.10.0"` and an explicit `prf` array, and advertise
that emitted profile as `ucanProfile` in `GET /api/v1/status`. At verification
the venue remains compatible with correctly signed older client tokens: an
absent `ucv` defaults to the current profile and an absent `prf` defaults to an
empty proof chain. An explicitly different `ucv`, malformed claim, invalid
signature, or invalid proof chain still fails closed with a specific diagnostic.
Defaults are applied only after the signature over the original JWT bytes has
been verified.

The venue signs the token with the **venue key pair** (the venue is the
issuer, acting on the authenticated caller's instruction) and returns the
complete signed token with its `iss`. The venue is the root of such a token,
so it is valid only at this venue (§5.6, "Roots"). An identity that signs its
own grants, with its own key or a held one (`key`, [HELD_KEYS.md](./HELD_KEYS.md)),
makes a root that is valid anywhere.

Resource rules at issuance (`UCANAdapter.handleIssue`):

- A **bare** path (`/w/`, `w/projects/`) names a resource in the namespace
  the request acts in, as everywhere else, and is absolutised before signing:
  in a venue-signed token a stored-bare path would denote the venue's own
  namespace (§3.1). For an agent that is its owner's namespace, which it may
  not grant. Empty paths and scheme forms are rejected.
- You pass on only what you could grant (`Engine.requireGrantable`). A
  principal may grant what it is root of:
  - its own resources, an agent's own DID included;
  - those of an identity it signs in as (a `did:key` and the identities
    nested below it);
  - those of its own agents, since an agent is its owner's.

  So may whatever acts with its authority: an agent with its owner's, a
  request under `admin/sudo` with the target's. That is the authority it has of
  its own, never what others have granted it. Its scope must include the right
  to grant, `grant/<can>`, as having no scope does, so an unrestricted agent
  that its owner controls grants what its owner could.
- Any other resource is issuable only under a held **granting right**
  (COG-17), or passed on by the venue itself with `prf` (below). The caller's
  transport-presented proofs must cover `grant/<can>` on the resource (proofs
  travel in the proof channel, never in operation input), and the minted
  `exp` must not outlive the enabling right (coverage is re-evaluated at the
  minted expiry, so a non-expiring mint requires a non-expiring enabling
  right). The `grant/…` rule binds token production; chain resolution stays
  grant-agnostic.
- A presented granting right remains bounded by every access token and the
  callable narrowing the issuing request. Their caps must cover
  `grant/<can>` on the resource, even when a valid proof independently grants
  that right. A use grant in the narrowing is not a granting right.
- Whatever the caller's right, the venue signs a root only over identities it
  hosts. A granting right cannot make it the root of an identity it does not
  host; that identity signs its own grants.
- With `key`, a held key signs the token as its own `did:key`. Bare paths are
  under that `did:key`, every entry must be a resource it is root of, and the
  caller needs `key/sign/grant` on the key.

**Passing on a held grant.** With `prf`, the issuance operation of COG-17
signs the next link of a chain instead of a root: the venue passes on part of
grants made to it, typically by another venue over that venue's resources.

```json
ucan:issue {
  aud: "did:key:zAlice...",
  att: [{ with: "did:web:b.example/w/shared/", can: "crud/read" }],
  exp: 1735689600,
  prf: ["<b.example's grant to this venue>"]
}
```

- Only the venue itself may supply `prf` (`Engine.isDirectVenue`): the
  authority passed on is the venue's, not the caller's.
- Each `prf` entry must be a valid UCAN JWT addressed to this venue, and one
  of them must cover every `att` entry now and through `exp`, so a
  non-expiring link needs a non-expiring parent. These are the checks a
  verifier makes of the chain (§4.4), made before signing.
- A token with proofs is never a root, so it cannot also grant the venue's
  own resources; those take a token without `prf`.
- The parents' caveats bind wherever the chain is used, because verification
  evaluates `nb` at every hop.
- A parent rooted in another venue's custodial user is refused until
  custodial attestation exists (C3b, §5.6).

The proofs are part of the token being signed, so they are operation input.
Proofs that authorise a request travel in the proof channel instead (§4.3).

### 4.2 Delivery

The issuer delivers the token to the audience through any channel:
- `agent:message` — agent-to-agent delivery
- API response — returned to the caller
- Out-of-band — email, shared document, etc.

The token is a CVM value (a map). It can be serialised, transmitted,
and deserialised without loss.

### 4.3 Presentation

The audience presents UCAN tokens in the `RequestContext` on a
**per-request basis**. Each request carries its own proof set — there is
no server-side token store and no session-level capability state.

Enveloped requests carry proofs in the body `ucans` array; **body-less
requests** (job observation GETs) carry the same JWTs comma-separated in
the `X-Covia-Ucans` header (`VenueHTTP.UCANS_HEADER`), explicitly attached
by the sender and verified identically at ingress
(`AuthMiddleware.headerUcans`). This is what lets a federated hop observe
the remote job it created. Authentication remains in `Authorization` on
both requests; these channels carry grants only.

```
RequestContext:
  callerDID: "did:key:zBob..."
  proofs: [<ucan-token-1>, <ucan-token-2>, ...]   ; full signed tokens
```

A request may carry multiple proofs. For example, a cross-user read
of Alice's workspace might require:
- A root UCAN from Alice granting Bob `crud/read` on `/w/`
- (For delegation) Bob's own sub-delegation UCAN if acting on behalf
  of Carol

The proofs travel with the request. This is the standard per-request UCAN
proof-presentation model, and two rules cover work that continues after the
request:

- **A check that happens later needs its evidence kept.** Grant proofs are
  kept only for work that continues after the request: a scheduled event
  keeps them with the event, and a recorded job keeps them in its entry,
  where no route reads them, as part of its state (JOBS.md, A job's state). They
  are kept in the form checked on arrival, with no second signature check,
  since the store is the trust boundary for the whole record. The work
  presents them again each time it acts, through `Engine.contextOf`, which
  checks what a live request would on arrival. They go when the work ends, and a job record
  never holds them, so exports hold none. They never appear in API output,
  never serve another record's work and are never handed to an agent.
- **Sign-in credentials prove presence and are never stored.** Deferred work
  that must act as the caller at another venue is scheduled at that venue.

#### Proof references

Proofs in the `prf` field can be either:
- **Inline** — the full signed token embedded directly (simple, self-contained)
- **By value ID** — a `/a/<hash>` path referencing a token stored in the
  venue's content-addressed asset store (bandwidth-efficient for repeated use)

Note: CIDs (IPLD content identifiers) are not used. Covia uses CAD3
value hashes as the native content-addressing scheme.

#### Transport

**REST API** separates authentication credentials from capability proofs:

1. **Request body `ucans` array** (or `X-Covia-Ucans` on body-less requests)
   — the portable grant envelope that survives
   cross-venue hops (e.g. `grid:invoke`) where HTTP headers are not
   preserved. These UCANs authorise actions; they never authenticate the
   request, select a user namespace, or instruct an operation:
   ```json
   POST /api/v1/invoke
   {
     "operation": "covia:read",
     "input": { "path": "did:key:zAlice.../w/notes" },
     "ucans": [<signed-token>, ...]
   }
   ```
   A relay request may also carry a target-audienced empty-`att` credential in
   this raw envelope. It is inert at the receiving venue and becomes a bearer
   only if the grid input explicitly selects `authenticateAs: "caller"`.

2. **`Authorization: Bearer <credential>`** authenticates the caller. An
   empty-`att`, audience-bound UCAN may be used as a self-sovereign identity
   credential; a capability-bearing UCAN is rejected in this slot. The
   credential is never added to `RequestContext.proofs`. Other accepted JWT
   credentials follow the same separation.

**Explicit sudo.** `user:sudo {did, operation, input}` is the instruction to
run one nested operation as another user. It requires a presented
`{with: <did>, can: "admin/sudo"}` grant, checked once as the call is made, and
the nested operation then runs with the user's whole authority, the delegate
its caller (`Engine.sudoContext`, [ADMIN.md](ADMIN.md)). A `admin/sudo` grant
on an ordinary invocation is inert.

**MCP**: Same separation. Tool call parameters may include grant `ucans`, and
the enclosing HTTP request carries its authentication credential in
`Authorization`:
```json
{ "path": "did:key:zAlice.../w/notes", "ucans": [<signed-token>, ...] }
```

**Grid operations** (`grid:run`, `grid:invoke`) explicitly select remote
authentication with `authenticateAs`:
```json
grid:invoke {
  operation: "...",
  input: {...},
  venue: "https://remote.example",
  authenticateAs: "caller"
}
```
`anonymous` is the default, `caller` requires a target-audienced empty-`att`
credential presented with the request, and `venue` is only for the venue itself. Credentials and grants
are forwarded in their distinct channels, filtered to the selected principal,
and only to a venue whose DID is proven. Grant presence never selects a mode.
See §5.6.

**Agent tool calls**: an agent's tool calls run as the agent, in its owner's
namespace, under its own `config.caps` as they stand at each check (§5.4).
The requester's proofs and credentials are never handed to the agent.

#### Caching (future)

Per-request proof presentation means every request carries its full
proof set. A future optimisation: venues can cache validated tokens
(keyed by CAD3 hash) and accept hash references in place of full tokens
for subsequent requests within a time window. Not implemented in Phase C1.

### 4.4 Verification

The venue verifies the proof chain on every request. No server-side
state is consulted — the proofs in the request are sufficient.

```
verify(proofs, requiredCapability):
  For each ucan in proofs:
    1. Verify ucan.sig against CAD3 hash using iss public key
    2. Check exp >= now and (nbf == null or nbf <= now)
    3. Check ucan.aud matches the caller's DID
    4. Check ucan.att contains a capability that covers requiredCapability:
       - with is equal or parent of required.with (path attenuation)
       - can is equal or parent of required.can (ability attenuation)
       - * covers any ability
    5. If prf is empty (root):                                  ; see §5.6
       - O = resource owner (DID in the with URI)
       - A = O's controlling authority:
           - if O ends in ":u:<user>"  → A = O without that suffix (the venue)
           - else                       → A = O (self-sovereign)
       - ucan.iss must == A
       - Trust: if A == O → accept (owner's own authority, self-certifying);
                if A is a venue (custodial O) → accept iff A is trusted
                (Phase C3 policy; local A == this venue is always trusted)
       - Resolve A's key, verify the root signature
       - Root reached — chain valid
    6. For each parent in prf:
       - Verify parent.aud == ucan.iss (continuous delegation)
       - Verify parent covers ucan.att (attenuation only narrows)
       - Recursively verify parent
  If any proof provides a valid chain: allow
  Otherwise: deny (uniform error)
```

Attenuation matching uses `Capability.covers()` from convex-core.

### 4.5 Delegation Chains

An agent can sub-delegate a narrower capability by signing a new token
that references the parent token in `prf`:

```
Root (Alice → Bob):
  iss: did:key:zAlice, aud: did:key:zBob
  att: [{ with: "/w/", can: "crud" }]
  prf: []

Delegation (Bob → Carol):
  iss: did:key:zBob, aud: did:key:zCarol
  att: [{ with: "/w/reports/", can: "crud/read" }]
  prf: [<root-token>]
```

Carol presents the delegation token. The venue verifies:
1. Bob signed it, Carol is the audience
2. Bob's `att` is covered by Alice's grant (sub-path, sub-ability)
3. Alice signed the root, Alice owns the resource
4. Both signatures valid, neither expired

The full proof chain travels with Carol's request.

### 4.6 Revocation

The venue does not implement revocation: an issued token holds until its
`exp`, and only sign-in keys can be revoked (`ManagedUsers`). COG-17 lets a
grantor revoke any grant it made; how the venue does so is an open question in
[VENUE_AUTHORITY.md](./VENUE_AUTHORITY.md).

### 4.7 Authenticating — lifting the public read-only scope

An unauthenticated caller runs under the venue's public identity, whose
default scope is **read-only** (`crud/read` on its own namespace + `asset/read`;
no `invoke`, so `POST /api/v1/invoke` of a compute op returns a `FAILED` job with
`"Capability denied"`). Two ways to gain invoke/write authority:

1. **Authenticate as yourself** — present a self-issued, empty-`att` UCAN
   identity credential:
   `Authorization: Bearer <ucan-jwt>`, with `aud` = the venue DID (from
   `GET /.well-known/did.json`). You then run as your own `did:key`, which is
   unrestricted within its own namespace (own-namespace implicit grant, §5.1).
   The SDKs mint and attach this for you (Ed25519 keypair auth); the MCP and
   REST endpoints both honour the header (§4.3).
2. **Widen the public scope (operator, trusted venues only)** — set
   `auth.public.caps` in the venue config. `"unrestricted"` removes the scope
   for anonymous callers entirely; an array of `{with, can}` grants widens it
   selectively. Only do this on a loopback-bound (`bindAddress: 127.0.0.1`)
   development venue, never a LAN/public-reachable one — it hands invoke
   authority to every anonymous caller.

---

## 5. Enforcement

### 5.1 Own-Namespace Implicit Grant

A user always has full capabilities over their own namespace. No UCAN
is needed for:
- Reading/writing/deleting own `/w/` and `/o/`
- Managing own agents (`/g/`)
- Accessing own secrets (`/s/`)

This is the "resource owner" root of every delegation chain. The venue
recognises the caller's DID as owning their namespace without requiring
a token.

**Reducing authority.** The full implicit grant is the default, and presented
proofs are **additive** — a UCAN only ever *adds* a grant, it never subtracts
from the caller's own authority. There is therefore no wire-level
self-attenuation: a caller never sends "everything" and then narrows it. To act
with reduced authority:

- **Within a venue** — hand the callee a narrower `Authority`
  (`Authority.of(did, grants)`). An owner spawning an agent gives it exactly the
  caps it should start with (its `config.caps`), which the agent may later
  *augment* with additional grants — e.g. a time-limited token (§5.2).
- **Externally** — present only the UCANs the request actually needs, never the
  caller's whole authority.

The explicit `user:sudo` operation is the deliberate boundary: a delegate does
not carry its own authority, nor the grants it presents, into the call. Within
it the request is the target user's: its `caller` is the delegate and its
`origin` is unchanged ([AUTHORITY.md](AUTHORITY.md#the-fields)), so acts that
need the user in person refuse it.

### 5.2 Cross-User Access

Cross-user data access normally requires a valid proof chain in the
`RequestContext`. The enforcement point extracts the target DID and path,
determines the required capability, and verifies the caller's proofs.
The common authority check also recognises public-resource access, controller
authority and target-side admission to agents (§5.3); those are explicit
sources of authority, not permission acquired by naming a foreign resource.

```
Bob requests: covia:read { path: "did:key:zAlice.../w/notes" }
  with proofs: [<ucan from Alice granting Bob crud/read on /w/>]

Venue:
  1. Extract target: did:key:zAlice, path: /w/notes
  2. Required capability: { with: "/w/notes", can: "crud/read" }
  3. Check proofs for a chain covering the requirement
  4. Verify signatures, attenuation, expiry
  5. Allow or deny
```

### Secret extraction

`secret:extract` reveals an exact name from the caller's own encrypted store.
It requires `secret/extract` on `s/NAME`; `secret/use`, `secret/write`,
`crud/read` and `invoke` do not imply this ability. An unrestricted owner
retains their normal own-resource authority. Another principal's grant does
not make extraction cross-user: names cannot be paths or DID URLs. The public
principal never extracts, even under unrestricted public access: its store
holds the operator's shared keys, which callers use under a grant.

Extraction is restricted to a direct result-only call, for example
`POST /api/v1/run` with `{"operation":"v/ops/secret/extract","input":{"name":"KEY"}}`.
Recorded `/invoke` jobs, MCP tools, agent/session/task contexts and nested
operation calls are refused, even with an extraction grant. Use the published
operation definition unchanged; custom output schemas and removed redaction
metadata are rejected before decryption. This keeps plaintext out of job
history, venue-wide events and schema-validation logs. Transient results
cannot be fetched through public job-status APIs. HTTP run responses use
`Cache-Control: private, no-store`.

Crypto operations do not turn a use into possession either. `crypto:derive-key` reads only
the caller's own secrets, because it stores the derived key where the caller
can extract it. `crypto:jwt-decode` never returns a stored token's signature,
which is its bearer credential.

After authorization, a missing secret fails with `SecretAdapter.SECRET_UNAVAILABLE`;
an unknown key version, ciphertext that does not decrypt or a malformed record
fails its integrity check, an `IntegrityException` with
`SecretAdapter.SECRET_INTEGRITY` ([ERRORS.md](ERRORS.md)). Neither exposes an
underlying exception or secret value. `secret:set` uses the atomic store-if-absent operation
and refuses collisions with `SecretAdapter.SECRET_EXISTS` unless `overwrite:true`
is supplied. Java callers can compare against these constants without embedding
message wording or listing names before attempting a write.

With `recordReadOnlyOperations:true`, ordinary extraction fails closed. An
explicit private run is possible only if the venue enables private jobs; it
must still meet every owner/direct-call restriction. Audit logging, when
configured, records the name, actor and success/failure, never the value.
The caller remains responsible for the returned plaintext. Do not give owner
credentials to an external agent: a client using those credentials over REST
is indistinguishable from the owner. Integrations should keep using `s/NAME`
references with `secret/use` instead.

### 5.3 Enforcement Points

Creating an entry changes the directory or map that holds it. A write that
creates therefore also needs `crud/write` there, or at the nearest level that
exists when several are missing. A grant on an existing file or key changes it
but creates nothing. This applies to:

- workspace keys (`covia:write`, `covia:append`, `covia:copy` destinations),
  checked within the write's atomic update;
- files on host, temp and DLFS roots, including `archive:extract` and
  `archive:zip` destinations;
- DLFS drives, which are entries of `[<owner>/]dlfs`.

A user's namespaces (`w`, `o`, …) always exist. So does a component's own drive
(Vault's, a DLFS-backed root's, a messaging or speech media drive): an
authorised write there creates it as its owner. A cross-user write reaches
only a user the venue already has (`VenueState.UNKNOWN_USER`), since a user's
record is an entry no grant of theirs covers.

| Point | Required Capability |
|-------|-------------------|
| `covia:read` / `covia:list` / `covia:slice` (cross-user) | `{ with: "<path>", can: "crud/read" }` |
| `covia:write` / `covia:append` (cross-user) | `{ with: "<path>", can: "crud/write" }`, and on the map that holds a new key |
| `covia:delete` (cross-user) | `{ with: "<path>", can: "crud/delete" }` |
| `file:read` / `file:list` / `file:stat` | `crud/read` on the resolved resource: `file://<root>/<path>` for host/temp roots, canonical `dlfs/<drive>/<path>` for DLFS targets |
| `file:roots` | `{ with: "file://", can: "crud/read" }` |
| `file:write` / `file:append` / `file:create` / `file:mkdir` | `crud/write` on the resolved file or DLFS resource, and on the directory that holds a new one |
| `file:setMetadata` | `crud/write` on the resolved DLFS resource, which must exist |
| `file:move` | `crud/read` and `crud/delete` on the resolved source, `crud/write` on the resolved destination and the directory that holds it |
| `file:copy` | `crud/read` on the resolved source, `crud/write` on the resolved destination and the directory that holds it |
| `file:delete` | `crud/delete` on the resolved file or DLFS resource |
| `dlfs:read` / `dlfs:list` / `dlfs:tree` / `dlfs:stat` | `{ with: "dlfs/<drive>/<path>", can: "crud/read" }` |
| `dlfs:listDrives` | `{ with: "dlfs", can: "crud/read" }` |
| `dlfs:write` / `dlfs:append` / `dlfs:create` / `dlfs:mkdir` | `{ with: "dlfs/<drive>/<path>", can: "crud/write" }`, and on the directory that holds a new entry |
| `dlfs:setMetadata` | `{ with: "dlfs/<drive>/<path>", can: "crud/write" }` on an entry that exists |
| `dlfs:createDrive` | `{ with: "dlfs", can: "crud/write" }` |
| `dlfs:delete` | `{ with: "dlfs/<drive>/<path>", can: "crud/delete" }` |
| `dlfs:deleteDrive` | `{ with: "dlfs/<drive>", can: "crud/delete" }` |
| `dlfs:renameDrive` | `crud/read` and `crud/delete` on `dlfs/<drive>`, `crud/write` on `dlfs/<to>` and on `dlfs` |
| `secret:list` | `{ with: "s/", can: "crud/read" }` (names only) |
| `secret:set` | `secret/write` on `s/<name>` |
| `hitl:list` | `{ with: "h/", can: "crud/read" }` |
| `hitl:request` | `hitl/request` on another user's `h/`; requests within the acting authority's own user family need no capability. Approved grants pass the issuance checks (§4.1); responding requires the inbox owner in person with whole authority |
| Job status/result, REST GET/SSE, Grid Job reads and A2A GetTask | `job/read` on `<owner>/j/<id>`; for a job in the account anonymous callers share, `crud/read` is enough (JOBS.md, Job abilities and lattice CRUD) |
| Job cancel/pause/resume/delete, including REST controls | `job/manage` on `<owner>/j/<id>`; response is an acknowledgement |
| Job message delivery and task-specific agent continuation | `job/message` on `<owner>/j/<id>`; agent routes also enforce agent access |
| A2A CancelTask / continuation | `job/read` plus `job/manage` / `job/message`, because A2A returns a Task record. An access token needs none of these on what it asked an agent (JOBS.md, Job capabilities) |
| `GET /api/v1/jobs`, and the caller's job count in `/status` | `{ with: "j/", can: "job/read" }`; `/status` leaves out the count without it |
| `secret:delete` | `{ with: "s/<name>", can: "crud/delete" }` |
| `secret:extract` | `{ with: "s/<name>", can: "secret/extract" }`, plus the direct-owner restriction in *Secret extraction* above |
| Any venue HTTP send, including model and bound-tool requests | `<ownerDID>/outbound` × `outbound/http/<method>`, checked at each send against the actual URL; [OUTBOUND.md](OUTBOUND.md) defines harness and infrastructure authority |
| Any adapter sending a secret (`apiKey`, `bearerSecret`, `secretHeaders`, `{s/NAME}`, an operation's `secretKey`, MCP `auth`, A2A auth) | `{ with: "<ownerDID>/s/<name>", can: "secret/use" }`, its `nb.url` checked against the request's destination |
| `websocket:connect` / `close`, `send`, `receive` / `list` | `websocket/manage`, `websocket/send`, `crud/read` on `<owner>/x/websocket/<name>`; opening and sending also need `outbound/websocket` for the address ([adapters/WEBSOCKET.md](adapters/WEBSOCKET.md)) |
| `http:*` with `bearerSecret: "oauth/<provider>"` | `{ with: "<ownerDID>/x/oauth/<provider>", can: "oauth/use" }`, its `nb.url` checked against the request's destination |
| `oauth:status` | `{ with: "x/oauth/", can: "crud/read" }`, or `x/oauth/<provider>` for one provider |
| `oauth:connect` | `{ with: "x/oauth/<provider>", can: "oauth/connect" }` |
| `oauth:complete` | `{ with: "x/oauth/<provider>", can: "oauth/connect" }`, and only by the account that started the connect |
| `oauth:disconnect` | `{ with: "x/oauth/<provider>", can: "oauth/disconnect" }` |
| `agent:create` | `{ with: "<ownerDID>/g/<id>", can: "agent/create" }` |
| `agent:info` / `agent:context` (cross-user) | `{ with: "<ownerDID>/g/<id>", can: "crud/read" }` |
| `agent:list` (and `GET /api/v1/agents`) | `{ with: "g/", can: "crud/read" }` |
| `agent:request` (cross-user) | `{ with: "<ownerDID>/g/<id>", can: "agent/request" }` |
| `agent:trigger` (cross-user) | `{ with: "<ownerDID>/g/<id>", can: "agent/request" }` |
| `agent:message` (cross-user) | `{ with: "<ownerDID>/g/<id>", can: "agent/message" }` |
| `agent:chat` / `agent:query` (cross-user) | `{ with: "<ownerDID>/g/<id>", can: "agent/message" }` |
| `agent:step` | `admin/agent` on `<ownerDID>/g/<id>`, plus the owner/own-run and whole-authority restrictions in §5.4; this is not a freely delegable cross-user execution endpoint |
| `agent:fork` | `agent/fork` on the source and `agent/create` on the new target, plus controller-authority checks |
| `agent:update` / `agent:summarise` / suspend / resume / delete / task-session administration (cross-user) | `{ with: "<ownerDID>/g/<id>", can: "agent/write" }` |
| `skill_load {ref}` outside the effective advertised index | `{ with: "<skill-ref>", can: "skill/load" }`, explicitly present even for an otherwise unrestricted agent; read authority remains separate |
| `more_tools` outside config, active loads and effective advertised skills | `{ with: "<operation-ref>", can: "tool/load" }`, explicitly present even for an otherwise unrestricted agent; subsequent bound tool calls enforce action authority, generic lookup additionally enforces `invoke` |
| `asset:store` / REST asset registration | `asset/store` on `<ownerDID>/a/` (`a/` in local caps) |
| `asset:get` | `{ with: "<ref>", can: "asset/read" }` or `crud/read` over the same hash; a path is read as data ([GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md) §4.6) |
| `asset:list` | `{ with: "", can: "asset/read" }` (unscoped in local caps) |
| `asset:pin`, archive output stored as an asset, A2A import asset | `asset/store` on `a/`, plus source reads and any binding write |
| Grid / REST generic operation invocation | `invoke` on the supplied operation reference (for example `v/ops/http/get`, `v/models/<provider>/<id>` or `o/<op>`), plus the action's resource checks |
| Rule management | `rule/manage` on `<owner>/x/rule/<name>`, and the owner acting directly; listing uses `crud/read` on `x/rule` ([RULES.md](RULES.md)) |
| `scheduler:list` / cancel / trigger | `crud/read` / `schedule/manage` on `<owner>/x/schedule/<id>`; scheduling gives no continuing control right, and the deferred invocation is checked when it fires ([GRID_SCHEDULER.md](GRID_SCHEDULER.md)) |
| `preferences:preferences` | `crud/write` on `x/preferences/<path>` (the root when no path is supplied); read through its view with `crud/read` ([PREFERENCES.md](PREFERENCES.md)) |
| Memory operations | Read/write the configured workspace path with CRUD, including the parent check when creating it |
| Vault and archive operations | Underlying file/DLFS read, write and delete checks; no separate `vault` or `archive` ability |
| Held keys and phrases | `key/*` leaves on `<holder>/x/crypto/keys/<key>` or `<holder>/x/crypto/mnemonics/<id>`; listing needs `crud/read` on both collections ([HELD_KEYS.md](HELD_KEYS.md)) |
| Token management | `admin/token/<access point>` or `mcp/token` on `<owner>/x/token/<name>`; listing uses `crud/read`, source authority and retained-bearer restrictions remain separate, and a user's own bearer needs the user in person ([ACCESS_TOKENS.md](ACCESS_TOKENS.md)) |
| Callable management / admission | `callable/manage` / `callable/call` on `<owner>/x/callable/<name>`; listing uses `crud/read`, a successful gate can also admit, and changing a callable needs source authority ([CALLABLES.md](CALLABLES.md)) |
| Venue, users, MCP management, P2P and outbound bypass | The exact resource/ability pairs and additional restrictions in [ADMIN.md](ADMIN.md); ordinary signed-in ownership does not grant venue authority |

**Asset creation scope.** Direct storage, REST metadata registration, pinning,
archive asset output and A2A import all require `asset/store` on the acting
account's `a/` collection. Source reads, binding writes and network requests
retain their own checks. A grant on one existing hash does not authorise adding
to the collection. Existing unscoped local `asset/store` grants still cover it;
they may now be narrowed to `a/`. Signed grants name `<ownerDID>/a/`.

**Target-side admission (#447).** Before proofs are consulted, the two "talk"
rows — `agent/request` (`agent:request`, `agent:trigger`) and `agent/message`
(`agent:message`, `agent:chat`, `agent:query`) on `<ownerDID>/g/<id>` — may be
admitted by the agent record's own `config.accepts`: none stated (the
default: nobody without a delegation), `"owner"` (nobody, and the owner
alone may talk to it: a [rule](RULES.md#an-agents-accepts) on the agent that
binds the owner's own agents and a delegation's holder too), `"venue"` (the venue operator — the venue
principal and what acts for it, never every user hosted here), `"anyone"`
(every caller, the anonymous public principal included), or an array of
principal DIDs (a user of this venue perhaps in short form,
[AUTHORITY.md](AUTHORITY.md#where-names-resolve)), each admitting what acts
for that principal (a user DID admits
that user and its agents, `<userDID>:g:<agentId>` that agent and the agents
under it; `"venue"` may appear as an entry). A caller uses an admission only
where the caps of every agent on its chain of controllers, and of its tokens
and callable, cover asking ([AUTHORITY.md](AUTHORITY.md#admission)).
Admission is the owner's standing statement, evaluated inside the same
single cross-user gate as proofs (`Engine.crossUserAllows`, see `Admission`),
for every way of asking, A2A included. It covers talking only: `crud/read`,
`agent/write` and `agent/fork` still need a delegation. An admitted request is
the caller's own, and the agent serves it under its own `caps`
([A2A_INTERACTION_AUTHORITY.md](./A2A_INTERACTION_AUTHORITY.md)). A malformed
policy is rejected at `agent:create` / `agent:update`.

File resources use URI form so they parse as standard hierarchical
identifiers (per UCAN convention for `with`): the configured root is the URI
authority, the in-root path is the URI path. DLFS resources are DID-scoped
paths — `dlfs/<drive>/<path>` is a namespace segment under the owner, like
`w/` (the bare form canonicalises to `<callerDID>/dlfs/…`). Grants nest
naturally:

| Grant | Covers |
|-------|--------|
| `file://` | root discovery and all host and temporary roots |
| `file://scratch/` | every path inside the `scratch` root |
| `file://scratch/agent-output/` | one subtree of one root |
| `dlfs/` | every drive of the owner |
| `dlfs/vault/documents/` | one subtree of one drive |

A configured File root backed by DLFS is only an addressing alias and subtree
jail. It does not create a second `file://` authority for the same data: File
operations enforce the underlying canonical DLFS resource. File operations can
also consume canonical own-drive and owner-DID DLFS references directly.

Granting `crud` (without a verb suffix) covers read+write+delete uniformly;
trailing-slash on the resource is the conventional way to cover a subtree.

**Own-namespace enforcement (scope).** The points above are the cross-user
checks (a *grant* of access to someone else's resource). A caller running under
a **narrower Authority** — an agent started with `config.caps` (§5.4) — has the
same capability check applied to its **own** operations as a *scope*: the op's
resource and each grant's `with` are canonicalised to absolute owner-scoped form
(a bare `w/records/item` → `<callerDID>/w/records/item`; DID-URL and `file://`
left as-is, `dlfs://` normalised as above), then matched with `Capability.covers`. Own and cross-user resources
thus match by one rule. A caller with no scope (the null-caps fast path) holds
the full implicit grant and is unaffected.

A scope, unrestricted or not, applies only to the request's own namespaces:
the one it acts in, its own DID's, and resources the venue does not host
(scheme and remote references). Another identity's resource that the venue
hosts is reached only by what the request holds: a presented grant, an
agent's admission, the public scope. A scope entry naming one gives nothing
there. `Engine.authorityCovers` applies this itself, so it holds whatever
resource a call site passes. A local path under a DID the venue does not host
names nothing here and is refused as another's (`Engine.requireLocalAccess`).

### 5.4 Agent Identity Models

Agents need capabilities to act in the world. The critical question is
**identity** — does the agent act as the user, or as itself? Covia supports
both models, and they compose naturally via UCAN delegation.

#### Identity versus namespace

An agent is a **sub-principal of its owner**, named
`<ownerDID>:g:<agentId>` — the same `g` namespace its state lives in, so one
vocabulary names it as a principal and as a lattice location. Suffixing a DID
is the existing convention (`<venueDID>:public`), and it composes over any DID
method. An adapter that is a message's source is named the same way,
`<venueDID>:x:<name>` as `x/<name>` is its path, or `<venueDID>:x:<name>:<segment>…`
for one of its sub-principals; neither holds any authority
([ADAPTERS.md](ADAPTERS.md#writing-an-adapter)).

Two questions must not be conflated, and the context answers them separately:

| Question | Accessor | Used for |
|---|---|---|
| **Who acted?** | `ctx.getAuthorityDID()` | attribution (`caller` on records of calls), delegation audience, granting authority |
| **Whose namespace?** | `ctx.getUserDID()` | bare path resolution, workspace, secrets, jobs, inbox |

For every ordinary principal the two are equal, so this is a no-op outside
agent execution (a request under `admin/sudo` is the user's own). For an agent, `w/foo` still means the **owner's** workspace —
that is the namespace it lives and works in — while the agent remains a
distinct principal. `RequestContext.grantsDenial` canonicalises bare paths
against `getUserDID()`, applying the same DID to the request resource and to
every grant's `with`, so agent `config.caps` written as `w/decisions/` keep
their meaning. The proof path is unaffected: a bare `with` in a token binds to
that token's signed `iss`.

An agent's own DID is its own as well: what is held under it, its keyring at
`<agentDID>/x/crypto/keys/`, it reaches under its own scope
(`Engine.requireLocalAccess`), and it may grant (§4.1). A scope names it
explicitly, since a bare path is the owner's. Its owner grants on its behalf,
the agent being its owner's; to use what the agent holds, the owner, like
anyone else, presents a grant.

The namespace is never parsed from a name: `Authority.of(did)` makes every DID
its own namespace, agent-shaped or not. Only the venue puts a principal in
another namespace, from a relationship it holds: running its own agent
(`Authority.ofAgent`). Whatever records a call names its `caller`, the
principal that made the call (COG-8), and is kept in that caller's account,
an agent's being its owner's; a record the venue keeps in an account leaves
out a caller that is that account (`covia.grid.Attribution`). Jobs,
scheduled events and HITL requests all do. A gate's input has the same shape
on a held grant and on a proof path (§3.3): its `caller` is who acted, and its
`request` says whose authority applies and how the request came in.

What a principal may do *now* is decided in one place, `Engine.context`.
`context(principal)` is a principal in its own namespace: the public principal
holds `auth.public.caps`, an agent-shaped DID holds nothing, and anyone else is
unrestricted there. `context(owner, principal)` is a principal a record of
`owner`'s names (a messaging binding, say): the owner, one of its agents with
its controller's authority under the agent's current `config.caps`, or the
public principal; the owner comes
from the record, never from the principal's name. An agent's context carries
the agent, not a copy of its caps: every point of action reads `config.caps`
as they stand then, and none once the agent is gone or terminated. `context(owner, principal,
proofs)` adds proofs it presented, and refuses a principal that does not act
in `owner`'s account (`Engine.NOT_IN_ACCOUNT`); a scheduled event fires
through it. Every inbound request starts from `context(caller)`
(`AuthMiddleware.callerContext`), and an agent's step runs as that agent
(`Engine.stepContext`, §5.4).

An admitted user may never be agent-shaped (`Engine.admitUser` rejects one), so
a name addressing an agent never also names a user. A bearer may authenticate a
nested agent identity on an identity-only route (AUTH.md section 5.2), but it
establishes no local execution relationship: the full subject is both actor and
namespace, with an empty capability scope, so the name grants no owner access.
Explicit authorization is required to act within another namespace.

Being a sub-principal is **proximity, not permission**.
`ctx.relationTo(target)` classifies a target as `SELF`, `OWNER`, `SAME_USER`
or `FOREIGN`, and that ordering may relax *friction* — an agent addressing its
own owner's HITL inbox needs no delegation — but never substitutes for a
capability check. What an agent may do is bounded by its capability scope, never
by its name.

#### Model A: User-Scoped Agent (Attenuated Delegation)

The agent has **no key of its own**. It acts as its own sub-principal DID
within the user's namespace, bounded by attenuated capabilities. The user
creates the agent and declares what it can do; no token is issued. The scope
in its `config.caps` has the shape of the delegation below.

```
User DID: did:key:zAlice...
Agent ID: Carol
Agent DID: did:key:zAlice...:g:Carol

Scope, as the delegation it amounts to:
  iss: did:key:zAlice
  aud: did:key:zAlice...:g:Carol        ; the agent sub-principal
  att: [
    { with: "did:key:zAlice.../w/decisions/", can: "crud/write" },
    { with: "did:key:zAlice.../w/enrichments/", can: "crud/read" }
  ]
  prf: []                               ; root grant from resource owner
```

When Carol's tool calls execute, they run as Carol under exactly these
capabilities, read from her `config.caps` at each check. Carol can write to `w/decisions/` but not
`w/vendor-records/`. She can read enrichments but not secrets.

**Identity:** `did:key:zAlice...:g:Carol` (a sub-principal of Alice)
**Keys:** None — the venue holds the relationship, and nothing is signed
**Granting:** by the rule for everyone (§4.1). An unrestricted agent its owner
controls grants what its owner could grant of its own right, its owner's
resources and its own, and never what others granted its owner; with caps, or
under a capped controller, only what they include the right to grant
(`grant/<can>`). `hitl:respond` refuses an agent
context outright, because answering an ask mints a grant *as the inbox owner*:
an agent reaching it would approve its own request with authority it may not
have. An agent that needs more asks its human, and only the human can answer.
A request through an access token answers only with all of the inbox owner's
authority ([ACCESS_TOKENS.md](ACCESS_TOKENS.md)), and only the owner in person
answers: never a callable's call, a delegate acting as the owner, an
operation a bot runs, or work a job or scheduled event carries on later
([VENUE_AUTHORITY.md](VENUE_AUTHORITY.md#how-it-works-today), "In person").

That guard is pinned to identity. An unrestricted agent holds no scope, which
the `authorityCovers` fast path passes; a scope-based defence would therefore
be absent on exactly the agent that most needs bounding.

**A request names one acting principal.** It acts with that principal's
authority, in the namespace its names resolve in (with the agent, session and
task its work belongs to). An agent acts with its controller's authority,
narrowed by its caps. Where its controllers lead out of its account, each
check works out the first controller outside it from the agents' records, as
it reads their caps, and decides under that controller's authority on names
resolved in the agent's namespace (`Engine.authorityFrame`,
`RequestContext.inNamespace`). A recorded job and a scheduled event keep only
the agent, so work it leaves acts with its controller as it stands.

**Each agent has a controller:** the principal whose authority it acts with,
as that principal's own request would hold it (`Engine.context`), the owner's
included: a user's is unrestricted in its namespace, and the public
principal's is the public caps, none while public access is off. Its harness
is that principal's frame as it stands, and its tool calls act as the agent
with that authority narrowed by its `config.caps`. The harness does not reach
what is held under the agent's own DID. Read as a delegation, the controller
is the issuer, the agent the audience and the caps the capabilities, with
`"unrestricted"` passing on all the controller has, so an agent never exceeds its
controller, at any depth (`Engine.agentContext`). Each point of action reads
the caps along the chain of controllers as they stand, so a controller narrowed
or gone bounds its agents' running work. A chain that loops has no authority at its root and
grants nothing, and two caveats that ask different things of the same grant
allow nothing (`CapabilityChecker.intersect`).

A controller has authority over the namespace of each agent it controls,
directly or through the agents it controls: everything under
`<owner>/g/<agent>/`, in its own right and whatever its own caps say
(`Engine.withControl`). Its agents act with that too, within their caps, so an
agent reaches its own namespace, and an unrestricted one reaches those of the
other agents its controller controls. A capability naming a path in full gets
no more than that: an agent reaches another agent's `n/` only if its caps name
it and its controller has authority there. Control is not a root, so it grants
nothing over those namespaces (§4.1), and what is held under an agent's own DID,
such as its keyring, stays the agent's.

It is the agent's owner unless the record stores another (`controller`, shown
by `agent:info` and `agent:list`). Whoever creates or forks an agent controls
it, meaning the principal whose authority the request acts with
(`Engine.actingPrincipal`): a user, an agent itself, or under `admin/sudo`
the user the delegate acts as. An input's `controller` names another, whose
authority the request must hold (`Engine.holdsAuthorityOf`): it is that
principal or an identity it signs in as, is its owner if it is an agent, or
acts unscoped in a namespace that is root of it. So a user may name itself or
its agents, and a capped agent only itself. A request made as an agent holds
that agent's authority however it is derived, and not the whole authority of a
controller its caps narrow. A delegate under `admin/sudo` acts as its target,
so holds what the target holds, and an agent it creates is the target's.

**An access token narrows the authority a request acts with.** A request through
an access token is its issuer's, acting with the issuer's authority narrowed by
the token's caps, read at each point of action as an agent's caps narrow its
controller's (`Engine.tokenContext`). It holds the issuer's whole authority
only when the token is unrestricted. A job or scheduled event it starts keeps
the token with its authority, and a token that no longer stands narrows that
work to nothing. Tokens and callables it creates have caps within its own and
stand without it; only an unrestricted token's request creates an agent.
Changing a token needs authority covering its caps, so a token never widens
itself.
[ACCESS_TOKENS.md](ACCESS_TOKENS.md) is the contract.

**Configuring an agent acts with its controller's authority.** The config
chooses the agent's harness, its transition operation and the context it
assembles, and how far its caps narrow its controller. So changing an agent's
config or controller (`agent:update`) needs `agent/write` on it and that
controller's authority, checked against the record in the same atomic update,
and for an agent its owner controls that is the owner's. So a capped agent or
a delegate holding `agent/write` cannot change the config of an agent its owner
controls, its own included. Changing only the state of an agent its owner controls, suspending or resuming
it, and managing its sessions need `agent/write` alone, and its owner may
always delete it.
`user:import` and `user:clone` keep a stored controller only when it is the
target user or one of its agents; any other agent returns to its owner.

The config's `caps` and `accepts` take no check of their own. `caps` narrow
what the agent does and cannot exceed its controller: a list of capabilities
gives it what they cover, and `"unrestricted"` all its controller has. An
agent is unrestricted only when its config says so: one created without
`caps`, or whose `caps` are set to `null`, has none, and its harness still
runs, answers and makes tool calls, which are refused (§5.5). An update that
leaves `caps` out keeps them, and a fork copies its source's unless it names
others. `accepts` admits others to talk to it (an older
public `a2a.caps` reads as `accepts: "anyone"`). Configuring mints no token,
and caps reach nothing of another identity's, which a request reaches only by
what it holds (§5.3). The owner's secrets are part of its namespace like any
other: an agent sends one only under `secret/use` in its caps, whether its
input names the secret or the operation it invokes does.

**The transition operation is the harness.** Each cycle, the run loop invokes
the agent's transition operation (`config.operation`) as a harness step, under
the harness context (`Engine.harnessContext`): its controller's frame as it
stands that cycle, driving the agent's execution (its session, task and
claim) in the owner's account. So what the harness starts, such as its model
calls, records the controller as its caller and is kept in the controller's
account, names in the agent's configuration resolve in the controller's
namespace, and a cycle has no caller. The agent's own places (`n/`, `c/` and
`t/`) resolve there only when the controller is in the agent's account; a
controller in another account names them in full. An agent controller's
authority is read from its caps at each check, and is none once it is gone; a
controller whose account is gone stops the run. The controller chose the operation when it configured the agent, so it
needs no invocation grant in the agent's caps. These configured transition
and model calls are bound framework calls; their resource checks use the
controller's current authority. The transition operation defines where the agent acts: it
switches what it does on the agent's behalf to the agent's own context
(`Engine.stepContext`), its controller's authority under its current
`config.caps`. A transition operation that never switches is not bounded by
the caps; that is the choice of whoever installs it.

The built-in runtimes, `llmagent:chat` and `goaltree:chat`, switch at each
tool call and for each load the agent makes or a caller adds (a session's
`loads`). Everything else they do is the harness's: assembling the context the
config names (the system prompt, `config.context`, `config.loads` and the
skills index), resolving the model setup, calling the model with the key its
operation names, reading the
configured tools' definitions and keeping the session's frames. The switch takes the
agent from the step's input, never its authority, whoever invokes the runtime
and whatever `config` its input carries. Only the agent's own run or its
owner may make an agent act, with all of the authority it acts with, and only
an agent that exists: a request a restricted access token or callable narrows
makes no agent act ([ACCESS_TOKENS.md](ACCESS_TOKENS.md)). The agent's own run is told
by the execution a request drives, which the venue gives only to the agent's
harness, its acts, a request through its access token and the work they keep,
never by who acts in it; a callable's call is never the agent's own run.

An external agent (AGENT_LOOP.md §2.2.1) has no transition operation. Asking
its backend (an A2A endpoint, a Claude Code project, another Covia agent) is
its harness's work under the same context, since its definition, fixed when it
was created, chose the backend, so its `config.caps` do not bound it. The
backend job is the controller's, kept in its account, and keeps that authority
across a restart (JOBS.md, A job's state).

**Best for:** Pipeline agents, task workers, scoped automations — anything that
operates within one user's namespace with restricted permissions.

**How it works at runtime:**

1. `agent:create` with `config.caps` declares the agent's scope; no token is
   minted, since the venue holds the relationship.
2. Every context the agent acts under (`Engine.context(owner, agentDID)`,
   `Engine.stepContext`) carries the agent, not a copy of its caps.
3. Each point of action (`Engine.requireAuthority`) reads `config.caps` as they
   stand then. Narrowing the agent with `agent:update` bounds work it already
   has running (orchestration steps, tool calls past their timeout, live
   Claude Code sessions, the rest of a cycle), and a deleted agent holds none.
4. Operations outside the scope are denied.

**Reading an agent's live caps.** An agent's scope lives at `config.caps`,
so read it via the config: `agent:info` (returns the record, whose `config.caps`
holds the array) or `covia:read g/<agentId>` then `.value.config.caps`. There is
**no** `g/<agentId>/caps` projection — `covia:read g/<agentId>/caps` returns
`{exists:false}` (a natural first guess that misleads). Caps are plain lattice
data under the config, not a separate slot.

**Example — AP Demo enforcement:**

| Agent | Allowed | Denied |
|-------|---------|--------|
| Alice | (no tools needed — extraction only) | — |
| Bob | `crud/read` on `w/vendor-records/`, `w/purchase-orders/`, `w/invoices/`; `crud/write` on `w/enrichments/` | Write to `w/vendor-records/`, `w/decisions/` |
| Carol | `crud/read` on `w/enrichments/`; `crud/write` on `w/decisions/` | Write to `w/enrichments/`, read secrets |
| Dave | `crud/read` on `w/`; `invoke` on orchestration | Write to `w/` (read-only manager) |

#### Model B: Independent Agent (Own DID) — not implemented

> **Status: design only.** `agent:create` has no `identity` option and mints no
> keys. Agents today are Model A sub-principals: a distinct DID that is not a
> key. An agent may hold keys in its own keyring and sign with them
> ([HELD_KEYS.md](./HELD_KEYS.md)), but its identity is not one of them. Model B
> is what an identity that *is* a key would add — being delegated to by other
> users as that key, and surviving migration to another venue.

The agent has its own **cryptographic identity** — its own Ed25519 keypair and
DID. It can sign UCANs, receive delegations from multiple users, and act
autonomously across the grid.

```
Agent DID: did:key:zCarolBot...

Delegation from Alice:
  iss: did:key:zAlice
  aud: did:key:zCarolBot
  att: [{ with: "did:key:zAlice.../w/decisions/", can: "crud/write" }]
  prf: []

Delegation from Bob's org:
  iss: did:key:zBobOrg
  aud: did:key:zCarolBot
  att: [{ with: "did:key:zBobOrg.../w/invoices/", can: "crud/read" }]
  prf: []
```

Carol can now operate across multiple users' namespaces, presenting
different proof chains depending on whose data she's accessing.

**Identity:** `did:key:zCarolBot...` (independent DID)
**Keys:** Ed25519 keypair generated at agent creation, stored in the venue's key store
**Best for:** Autonomous agents, cross-organisation workflows, agents that serve
multiple users, agents that need to issue their own sub-delegations.

**How it works at runtime:**

1. `agent:create` with `identity: true` generates a keypair and DID for the agent
2. Agent's DID is recorded in the agent record and discoverable via `agent:query`
3. Users delegate capabilities to the agent's DID via `ucan:issue`
4. Agent stores received UCANs (in `state` or a dedicated token store)
5. On each run, level 2 creates a RequestContext with the agent's DID and attached proofs
6. When accessing cross-user data, the agent presents the relevant proof chain
7. The agent can sub-delegate to other agents by signing its own UCANs

#### Composing Both Models

The models compose, and the sub-principal DID is the hinge: a Model A agent
already *is* a principal, so upgrading to Model B means giving that principal a
key, not renaming it. An independent agent can be constrained by the
delegations it receives — it can only do what someone has explicitly granted.

Note the trade the nested name makes. It survives persistence (the owner is
recoverable from the DID) and it reads unambiguously, but it is not
self-certifying, so it cannot travel to a venue that does not host the owner.
A flat `did:key` would invert both properties. That is the real distinction
between the two models, more than the presence of a keypair.

```
                    Alice (user)
                   /           \
            [Model A]        [Model A]
           Carol (scoped)    Bob (scoped)
           w/decisions/*     w/enrichments/*
                |
          [Model B upgrade]
           Carol gets own DID
                |
           Carol can now receive
           delegations from other users
```

A practical pattern: start with Model A for simplicity and predictable
scoping. Upgrade to Model B when the agent needs cross-user access or
must act as a principal in federated workflows.

#### Agent-to-Agent Delegation

With Model B, agents can delegate to each other:

```
Alice delegates to Dave (Model B):
  iss: did:key:zAlice
  aud: did:key:zDaveBot
  att: [{ with: "did:key:zAlice.../w/", can: "crud" }]

Dave sub-delegates to Carol (Model B):
  iss: did:key:zDaveBot
  aud: did:key:zCarolBot
  att: [{ with: "did:key:zAlice.../w/decisions/", can: "crud/write" }]
  prf: [<alice-to-dave-token>]
```

Carol can write decisions in Alice's namespace, via a delegation chain
that flows from Alice through Dave. Dave's sub-delegation is attenuated —
Carol gets write on `w/decisions/` only, not the full `w/` that Dave has.

This is the standard UCAN delegation chain model applied to agents.

### 5.5 Enforcement in the Tool Call Loop

When level 2 dispatches a tool call during the agent's run, it constructs
a RequestContext for the tool invocation. The context determines enforcement:

| Agent Model | RequestContext | Enforcement |
|-------------|---------------|-------------|
| Unrestricted (`caps: "unrestricted"`) | The agent's DID in its owner's namespace, no scope | All its controller has |
| Model A (attenuated) | The agent's DID in its owner's namespace, scoped by its `config.caps` (empty when it was given none) | Every point of action checks the caps as they stand then |
| Model B (independent, not implemented) | Agent's own DID + presented proof chain | Full UCAN verification on every operation |

Two complementary checks apply, both built on the same `Capability.covers`
matcher over canonical owner-scoped resources (§3.1):

- **`CapabilityChecker`** enforces a *scope* — the agent's config `caps`
  (§5.4) — at each operation's point of action (`Engine.requireAuthority`),
  tool calls included. A scope can only narrow.
- **`Engine.crossUserAllows`** authorises *cross-user* access against
  presented proofs (§5.2). A proof grants reach into another namespace.

The difference between agent models is which identity and caps the
RequestContext carries; the matcher is shared.

For Model A, the agent's tool calls go through a **restricted
RequestContext** instead of inheriting the user's full access. The venue is
the enforcement mechanism: it holds the agent's scope and checks it, as it
stands, on every tool call.

#### The `invoke` ability under a scope (#211)

`invoke` authorises looking up an operation at a permitted location and
starting a Job to run it. The grant's `with` names that operation reference or
a tree containing it; matching uses whole path segments. For example,
`{with: "v/ops/http", can: "invoke"}` covers `v/ops/http/get`, but not
`v/ops/http-extra/get`. It does not grant access to resources the operation
reads, writes, or otherwise uses, and never lends the authority of the
operation's author, publisher, or executing venue.

A directly bound tool calls its particular operation without an `invoke`
grant. The binding comes from the serving tool registry, an agent's available
tool palette or an MCP token's tools, not a caller-supplied operation
reference. Its action still
needs the appropriate authority: a direct write tool needs `crud/write` on
its target. Passing that same operation reference to a generic invocation
surface needs `invoke` on the reference **as well as** the write authority.
Creating a Job is not by itself a reason to require `invoke`. An agent call
that names a raw operation reference outside its bound palette is a generic
invocation and requires the location grant, even when carried in a tool call.

Generic invocation surfaces include REST `/invoke` and `/run`, and the
`grid:invoke` and `grid:run` tools, and the target of `user:sudo`. A direct
call to `grid:run` is a bound tool call, but that tool's action is to invoke the operation in its `operation`
argument: the `invoke` grant must cover that target, not merely
`v/ops/grid/run`. Scheduled reference invocations check the target when they
fire. The target's resource checks apply in every case. An invocation may be
accepted as a Job and then fail an authority check before its action.

Within an agent's `caps`, `{can: "invoke"}` (equivalently
`{with: "", can: "invoke"}`) permits arbitrary operation locations. It grants
no additional resource authority. A caller can instead name one location or
subtree, such as `o/reports` or `did:web:publisher.example/o/reports`.

Reading a private definition is a separate check. A binding in `config.tools`
must be readable so the runtime can obtain its metadata; an invocation grant
alone does not make that metadata readable. Venue catalog definitions under
`v/ops` are public. A callable's path is not read but called
([CALLABLES.md](CALLABLES.md#invoking-a-callable-by-its-path)). Hash
references are checked in the form supplied: a grant on `o/reports` does not
follow a hash or another alias to the same definition.
An internal call already bound to a definition does not gain arbitrary lookup
authority from that definition or from its recorded `op` field.

The definition resolved for a call is the definition executed. A location
grant follows later changes to its binding on subsequent calls; it does not
pin an adapter or immutable content. An adapter restriction could be added as
a future caveat, intersecting location permission with the resolved adapter.
There is no adapter caveat today: unknown caveats fail closed. A directory
named `http` is not evidence of which adapter a definition uses.

### 5.6 Trust Anchors and Federation

> For how a resident **agent** obtains a user-signed token to act on another
> venue — the human signs client-side, the venue only transports — see
> [HITL_TOKEN_TRANSPORT.md](./HITL_TOKEN_TRANSPORT.md) (COG-19, design;
> covia#292).

Every delegation chain terminates in a **root** — a token whose `prf` is
empty. The single question that makes verification federatable is: *who is
allowed to sign that root?*

**Roots.** A venue accepts two kinds of root and no others
(`Engine.rootAuthorityPolicy`):

- **An identity**, for its own resources and those of every identity a venue
  accepts it as signing in as: a `did:key` and the identities nested below it
  (`did:key:zKim:g:bot`, `did:key:zKim:u:bob`), by the rule authentication uses
  (`VenueAuthenticator.signsInAs`). A `did:web` signs in as nothing below it,
  since its colons are URL path segments. These roots are self-certifying and
  count at every venue.
- **The hosting venue**, for everything it hosts (`Engine.isHosted`): its
  users, self-sovereign or not, their agents, and its own namespaces. A venue
  has authority over the users it hosts and must sometimes act for them. Its
  roots count only at itself; whether another venue accepts a venue's
  attestation for its custodial users is the trust question below (Phase C3b).

Being a root confers nothing by itself: a root reaches another identity's
resources only through a grant it signs. Owners are compared as written, as
users are keyed and grants matched, so a differently encoded DID names nothing
hosted.

**Across venues, the trust anchor is the authority over the resource owner.**
A resource URI names its owner (§3.1: `did:…/w/notes` is owned by `did:…`).
The root of any chain granting access to it at another venue must be signed by
that owner's controlling authority — which is read directly off the owner's DID:

| Owner DID form | Identity class | Controlling authority | Root signer | Trusted because |
|----------------|----------------|-----------------------|-------------|-----------------|
| `did:key:z…` | **Self-sovereign** | the owner, or a `did:key` it is nested below | that identity (identity-signed) | `did:key` is self-certifying — the key *is* the DID |
| `did:web:host` | **Self-sovereign** | the owner themselves | the owner (owner-signed) | resolved from `https://host/.well-known/did.json` |
| `<venueDID>:u:<user>` | **Venue-custodial** | the controlling venue (`<venueDID>`) | that venue (venue-**attested**) | the verifier's trust policy accepts that venue |

The custodial authority is obtained by stripping the `:u:<user>` suffix that
the venue appends when it mints a user's DID (`LoginProviders`), yielding the
venue's own DID; a `did:web` custodial DID additionally resolves at
`/u/<user>/did.json`.

**Owner-rooted (self-sovereign).** A user who holds their own key signs their
own root. Nothing but their signature is consulted — no venue is asked, no
trust list, no config sync. This is fully federated by construction: any venue
can verify a `did:key` root offline. This is the model for embedded/desktop
owners (each app holds its keypair — see the [Embedded Venue](https://docs.covia.ai/docs/operator-guide/embedded-venue)
recipe) and the target for cross-venue delegation.

**Venue-attested (custodial).** An OAuth user has no key of their own; the
venue holds their identity. That venue signs on the user's behalf — the root
token's `iss` is the **controlling venue**, and the token is an *attestation*:
"I hold this user's identity and I vouch for this grant over their namespace."
This is not the venue claiming authority over arbitrary data — it is scoped to
the namespaces of the users it controls. A verifying venue accepts such a root
only if its **trust policy** accepts the attesting venue (Phase C3).

**The verifier's own identity matters only for what it hosts.** A venue
verifying a request asks: does the chain root in the resource owner's
controlling authority, and (for a custodial root) do I trust that authority?
It never requires the root to be its *own* signature. Its own root over what
it hosts is the **degenerate case** where the controlling authority is the
verifying venue itself. Accepting "iss == the owner's controlling authority,
and trusted" as well is what unblocks federation (#100).

#### Trust policy for attesting venues (Phase C3)

Self-sovereign roots need no policy — they are self-certifying. Only
**custodial** roots signed by a *remote* venue require a decision, and the
degenerate local case (attesting venue == verifying venue) is always trusted.
For genuinely remote attestations the verifier applies a configurable policy;
the design supports, in increasing flexibility:

1. **Trusted-issuers allowlist** — `auth.trustedIssuers: [did:web:a.example, …]`.
   Simple; explicit; needs manual sync.
2. **Organisation root** — venues in one org each hold a delegation from a
   shared org DID; a custodial attestation is trusted if it chains to that
   root. No per-venue enumeration.
3. **DID-document discovery** — resolve the attesting venue's DID document and
   apply a policy expressed there (e.g. a federation membership claim).

These are layered, not exclusive: an allowlist can ship first, an org root
added later, without changing the verification core — which only needs
"resolve authority A's key; is A trusted for this owner?" The policy is the
*only* federation-specific surface; the chain-walking, attenuation and temporal
checks are identical to the single-venue path.

#### Forwarding authority across venues

The section above is the *verifying* side (venue B). The complement is the
*forwarding* side: when venue A relays a caller's request to B (e.g.
`grid:invoke`, `grid:jobStatus`), the caller's authority must travel with it —
**by default**, not opt-in. A cross-venue request that drops the caller's
authority is anonymous, which is a safe stopgap but not federation; the target
is that A forwards, and anonymous becomes the explicit choice for genuinely
public operations.

Two things travel, and they are treated differently:

- **Proofs (UCANs) — carried freely.** They are self-authenticating: B verifies
  each against the resource owner's authority (owner-rooted / attested, above).
  B never *trusts* a forwarded proof, it *verifies* it — so relaying them is
  safe. The `ucans` request-body array (§4.3) is the transport channel that
  survives the hop (headers do not).
- **Identity — carried only as a *proof*, never an assertion.** A must not put
  a bare "caller = Alice" claim in the request and have B believe it: A could
  claim any DID (the spoofing hole). A forwarded identity is only admissible if
  B can verify it:
  - **Self-sovereign caller** (`did:key`): the caller signs the request/UCAN
    with their own key; A relays the signature; B verifies it directly (no
    trust in A). The caller audiences their UCAN to **B** (or to the resource),
    not to A — a token audienced to A cannot be replayed at B.
  - **Custodial caller** (OAuth on A, `<A>:u:<user>`): the caller has no key, so
    **A attests** — A signs "my user `<A>:u:<user>` authenticated to me, and I
    forward this grant on their behalf," re-audienced to B. B accepts the
    attestation iff its trust policy accepts A (the venue-attested root, above).

**Sequencing (safety-critical).** Identity-forwarding must not ship before B
can verify what is forwarded — otherwise B cannot tell a real relayed identity
from a spoofed one, which is *worse* than anonymous. So it follows the
verification phases exactly: **proofs + self-sovereign signatures with C3a**
(shipped — see below); **custodial attestations with C3b** (the trust policy
exists).

**Source and destination authority.** The source checks permission to invoke a
dynamically selected operation and enforces outbound and credential-use policy.
The destination authorizes execution and direct Job actions using the selected
remote identity and grants. A local scope neither prohibits remote calls nor
attenuates a deliberately supplied remote credential. Direct remote Job actions
therefore do not need additional source-side grants on the remote Job. Local Job
controls remain local: permission on an owning proxy authorizes the framework's
bound remote cancellation attempt; cancelling a result waiter only stops waiting.
See [JOBS.md](JOBS.md#remote-authority-and-host-binding). Explicit credential
selection is essential: neither a local grant nor tool availability authorizes
implicit use of another principal's login.

**C3a implementation (shipped).** Authority travels **only in the `ucans` proof
channel** — never as operation data (which is persisted in job records).
Authentication mode is a non-secret, explicit grid parameter; credentials use
the authentication channel. The three concerns never infer one another:

- **Proofs are relayed, filtered to the provably admissible.** The caller's raw
  transport UCANs (`RequestContext.getRawUcans()`; the parsed maps cannot be
  re-signed) are relayed in the hop's `ucans` body array. The relay drops only
  what is *provably inert* at the target — expired/unparseable tokens, and
  tokens audienced to an identity that is not the hop's principal (e.g.
  grants audienced to this venue when the caller is the hop's principal). Deeper filtering
  is not provable (the relay cannot know which resources an operation on the
  target touches, nor generally the target's DID before contact), so
  presentation remains the *caller's* disclosure decision: present per-request,
  not a wallet. The inbound bearer authenticates only to the relaying venue and
  is never replayed elsewhere (§4.4).
- **Identity token** — the caller mints a UCAN with an **empty `att`**,
  audienced to the **target** venue and carries it to the relay in the raw token
  envelope. It grants nothing and is inert at the relay. Only an explicit
  `authenticateAs: "caller"` request causes the relay to install that credential
  in the target request's `Authorization` header. The target verifies the
  caller's own signature — zero trust in the relay. The credential proves the
  caller's presence and the relay never stores it, so the hop lasts only as
  long as the venue runs: after a restart a recovered job that signed in this
  way ends, its reason naming the remote job and its venue for the caller to
  follow it there. Deferred work that must act as the caller at another venue
  is scheduled at that venue: a scheduled hop has no credential, and fails
  saying so (`VenueConnection.NO_CALLER_CREDENTIAL`).
- **Venue identity** — `authenticateAs: "venue"` has the venue hop as itself,
  and only when the venue itself is the caller (`Engine.isDirectVenue`): not
  its agents, and never by delegation. Whoever authenticates as a principal
  holds all of its ambient standing — at the target, and at the venue itself
  when the target is its own URL — so a right to it would amount to every
  right the venue has. A user reaches the venue's own resources at a target
  through capabilities instead: a `ucan:issue` grant from the venue, presented
  with `authenticateAs: "caller"` (custodial users through C3b attestation).
  A grant a target made to this venue reaches a user the same way: the venue
  passes on part of it with `ucan:issue` and `prf` (§4.1).
- **Target identity** — a credential (`caller` or `venue`) is sent only to a
  venue proven to hold the DID it is audienced to, by a mechanism the operator
  lists in `auth.venueProof` (CONFIG.md). By default that is its address — a
  `did:web` venue at `https://<host>` or plain http on loopback, whether the hop
  names it by that DID or by that address — and then a challenge, which proves
  a `did:key` venue that answers a fresh nonce with a proof naming the address
  dialled. A target named by URL states its DID at `/.well-known/did.json`; a
  DID no listed mechanism proves there is refused before any credential leaves,
  and a recovered job that authenticated as the venue proves its target again
  before authenticating again. `auth.requireVenueProof: false` takes the stated
  DID instead, for test venues.
- **`authenticateAs: "anonymous"`** is the default and sends neither identity
  nor grants, even when valid credentials or grants were presented locally.
- **Local targets** carry the caller's verified proofs into the local context
  (`LocalVenue.setProofs`), so a local hop keeps authority exactly like a
  remote hop forwards it (closes covia#102 Finding 1).

---

## 6. Implementation Phases

### Phase C1: Signed UCAN Tokens ✓

- `Capability.covers()` in convex-core for attenuation matching
- `ucan:issue` creates venue-signed roots, valid at that venue, over the
  identities it hosts (§4.1)
- `ucan:verify` operation verifies a token against the venue's trust policy and explains the verdict (validity, chain depth, root issuer, per-capability root-authority, optional would-it-authorise check)
- Tokens presented per-request in `RequestContext.proofs`
- Signature verification on every capability check
- Time bounds (`exp`, `nbf`) enforced
- Cross-user reads work when valid proof is presented

### Phase C1c: Issuer-bound bare resources + granting surface ✓ (COG-17)

- Bare `with` in signed tokens resolves against the token's `iss` at
  evaluation (`normaliseProofs` in `proofsCover`, per chain hop)
- `ucan:issue` absolutises bare paths in the namespace the request acts in
  before signing; mints over a resource the caller is not root of only under
  a presented `grant/<can>` granting right, with `exp` capped by the right's
  validity; the venue roots no identity it does not host
- `ucan:verify` canonicalises bare queried resources against the audience
  so diagnostics match enforcement
- Verification remains grant-agnostic — `grant/…` binds production only

### Phase C2: Delegation Chains (partly done)

- ✓ Proof chains are checked at every link
- ✓ Each link can only narrow access
- Not built: withdrawing grants (see §4.6)

### Phase C2a: Agent Capability Scoping (Model A)

C2a done, in a different way: an agent's `caps` limit it at every action. No token is issued.

### Phase C2b: Independent Agent Identity (Model B)

- `identity: true` on agent create generates Ed25519 keypair + DID
- Agent DID stored in record, discoverable via `agent:query`
- Agent can receive delegations from any user
- Level 2 uses agent's DID in RequestContext for tool calls
- Agent can sign its own UCANs for sub-delegation
- Agent-to-agent delegation chains

### Phase C3: Federation

Trust anchored at the resource owner, not the verifying venue (§5.6). Each
track has a *verifying* half (venue B) and a *forwarding* half (venue A); they
land together, in order of dependency:

**C3a — Self-sovereign** (current behaviour).
- *Verify:* root authority follows the §4.4 rule — the chain root must be signed
  by the resource owner's controlling authority (self-sovereign owners verify
  offline via `RootAuthorityPolicy.SELF_SOVEREIGN`, a `did:key` also for the
  identities nested below it), or by this venue for the identities it hosts
  (§5.6, "Roots"). The generic primitive
  (chain walk + root-authority policy + pluggable DID verification) is
  convex-core `UCANValidator` (Convex-Dev/convex#635); covia's `proofsCover`
  composes the policy.
- *Forward:* the grid wrapper relays the caller's authority per §5.6 — proofs
  filtered to the provably admissible; explicit `authenticateAs` selects
  anonymous, caller-credential, or venue-credential authentication, the last
  only for the venue itself.

**C3b — Venue-attested (custodial).**
- *Verify:* accept a root signed by a *remote* controlling venue for its
  custodial user (`<venueDID>:u:<user>`), gated by a trust policy — allowlist
  first (`auth.trustedIssuers`), org-root / DID-discovery later (§5.6).
- *Forward:* A attests on behalf of its custodial user (§5.6) and relays the
  attestation, re-audienced to B.

This is the only federation-specific surface; everything else (chain walk,
attenuation, temporal) is shared with the single-venue path.

---

## 7. Differences from Standard UCAN

| Aspect | Standard UCAN | Covia UCAN |
|--------|--------------|------------|
| Canonical encoding | DAG-CBOR (IPLD) | CAD3 (Convex lattice encoding) |
| Content addressing | CID (multihash + multicodec) | CAD3 Value Hash (SHA3-256) |
| Data types | IPLD schema types | CVM types (AMap, AVector, AString, CVMLong, Blob) |
| Transport encoding | DAG-JSON or JWT | JWT (interop transport); CVM JSON for lattice-native exchange |
| Storage | Application-specific | Lattice `/a/` namespace (content-addressable, replicated) |
| Key types | Ed25519, P-256, secp256k1 | Ed25519 (Convex native) |
| DID methods | Any | Built in: `did:key`, `did:web`; method resolvers are extensible (for example future `did:convex`) |
| Revocation | Application-specific | Not implemented ([§4.6](#46-revocation)) |
| Merge semantics | None (tokens are immutable) | CAS lattice merge (immutable, union) |

The conceptual model — issuer, audience, attenuated capabilities, delegation chains, cryptographic verification — is identical. Only the encoding layer differs.

---

## Related Documents

- **GRID_LATTICE_DESIGN.md §6** — Original capability model specification
- **AGENT_LOOP.md §3.5** — Agent tool palette and capability-gated tools
- **[UCAN Specification](https://github.com/ucan-wg/spec)** — Upstream UCAN spec
- **[W3C DID Core](https://www.w3.org/TR/did-core/)** — DID and DID URL syntax
