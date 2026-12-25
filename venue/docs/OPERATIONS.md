# Operations: Naming, Discovery, and Resolution

This document defines how operations are named, discovered, and resolved on a Covia venue. It introduces the `/v/` virtual namespace for venue-provided defaults and replaces the global `engine.operations` registry with lattice-native discovery.

**Reference docs:**
- `venue/docs/GRID_LATTICE_DESIGN.md` — namespace model, `/o/` semantics, virtual-namespace resolvers, capability hierarchy.
- `venue/docs/UCAN.md` — capability tokens (referenced for write-side admin delegation; reads are resolver-enforced and need no UCAN).
- `covia-docs/docs/protocol/cogs/COG-005.md` — asset metadata format.
- `covia-docs/docs/protocol/cogs/COG-007.md` — operation specification.

**Related work:**
- [covia-ai/covia#78](https://github.com/covia-ai/covia/issues/78) — unify budget / overflow semantics across `covia:read` / `covia:slice` / `covia:inspect`. Improves catalog-browsing UX but not blocking.
- [covia-ai/covia#79](https://github.com/covia-ai/covia/issues/79) — toolsets (exploratory follow-up).
- [covia-ai/covia#80](https://github.com/covia-ai/covia/issues/80) — bridging external MCP servers into the catalog (exploratory follow-up).

---

## 1. Design rationale

Operations on a Covia venue must be:

- **Resolvable by name in the caller's own namespace**, not by adapter dispatch strings. The format of `operation.adapter` is the adapter's internal dispatch concern; it should not leak as the canonical user-facing name.
- **Discoverable through generic lattice primitives** (`covia:list`, `covia:read`, `covia:slice`), not through a special-case discovery API. Discovery becomes federated for free — listing a remote venue's catalog uses the same primitive as listing the local one.
- **Scoped per caller**, so a user's own operation pins coexist with venue-provided defaults without collision and without forcing every user to see the same flat list.
- **Stored in one place** — the lattice — without parallel data structures. The lattice is the source of truth.

The design therefore has two namespaces for operations:

- `/o/` — per-user operation pins (existing, unchanged from `GRID_LATTICE_DESIGN.md`)
- `/v/ops/` — venue-provided operation defaults (new, virtual prefix)

Discovery is `covia:list` on either. There is no global `engine.operations` registry, no `covia:functions` discovery op, no `operation.adapter` parsing for naming. Every operation reachable by name is reachable through lattice resolution; the catalog IS the lattice.

This document does not invent new metadata fields or adapter conventions. It uses the lattice primitives that already exist (`covia:list`, `covia:read`, namespace resolution, DID URLs) and adds one new virtual namespace prefix for venue-scoped globals.

---

## 2. Goals and non-goals

**Goals**

- Operations have **resolvable names**, not adapter dispatch strings, as their user-facing identity.
- Discovery of operations is **just lattice listing** — no special-case API.
- Per-user pins (in `/o/`) and venue-provided defaults (in `/v/ops/`) are first-class citizens with the same access pattern.
- Federation works for free: discovering operations on a remote venue is just listing a remote DID URL.
- The catalog is **scalable** by construction — pagination is the existing `covia:list` / `covia:slice` API.
- Access policy is **intrinsic to the namespace**, not a separate UCAN dance: the resolver enforces it.
- Consistent with COG-5 / COG-7 (no new metadata fields), and with the GRID_LATTICE_DESIGN namespace and resolver model.

**Non-goals**

- A new metadata schema or new top-level fields on operation assets.
- A new adapter dispatch convention. Adapters remain free to use any `operation.adapter` format internally.
- Changes to the existing `/o/` user namespace semantics (mutable, schema-enforced, open-read defaults). `/o/` stays as specified in GRID_LATTICE_DESIGN §4.
- A search index over operations. Listing + client-side filter is sufficient.
- Multi-admin authentication for `/v/` writes — the venue keypair is the sole admin authority. UCAN delegation to admin users is a future extension.

---

## 3. Namespace model

Two namespaces are involved:

### `/o/` — per-user operations (existing, unchanged)

User-owned, mutable, per-user. Each user has their own `/o/` lattice region under their DID's user record. Users write here to pin operations under names of their choosing — aliases for venue defaults, custom orchestrations they author, or references to operations on other venues.

Semantics, access control, and pin-to-`/a/`-on-invoke behaviour are as already specified in `GRID_LATTICE_DESIGN.md` §4.3 and §4.4. **This document does not change `/o/`.**

### `/v/` — venue globals

`/v/` is a **context-rooted namespace**, like `n/` and `t/` (GRID_LATTICE_DESIGN §4.5). It is not a top-level lattice region; it is a read-only view of an existing storage location.

**Resolution.** `/v/<rest>` resolves to the venue user's workspace at `w/global/<rest>`. Concretely: `v/ops/json/merge` is the same lattice cell as the venue user's workspace path `w/global/ops/json/merge`. The venue is treated as a user — it has its own DID (already used for JWT signing, UCAN issuance, and DID document publication) and therefore has a user record with a `/w/` workspace. Its `/w/global/` sub-tree is the place it publishes public data.

**Why this design.** Storage reuse — `/w/` is already a per-user mutable region with persistence, sync, lifecycle, and capability semantics built in. The venue user's `/w/` gets all of this for free. The convention `w/global` is intentionally not load-bearing infrastructure: any user can publish their own `w/global` bulletin board. The `/v/` prefix is syntactic sugar that defaults the resolved DID to the local venue, sparing clients from the discovery step.

### Sub-namespaces

| Path | Purpose |
|------|---------|
| `/v/ops/` | Venue-provided operations catalog |
| `/v/info/` | Venue identity, version, adapters, protocols |
| `/v/adapters/<name>/` | The adapter-owned subtree: `info` (same record as `/v/info/adapters/<name>`), `config` (only what the adapter explicitly publishes via `AAdapter.publicConfig()` — an allow-list of its own settings, nothing by default; e.g. `orchestrator` publishes `maxItems`/`maxConcurrency`), and its `ops/…`, `skills/…`, `templates/…` mirrored from the canonical catalog (same values; a mirror path resolves and invokes exactly like the canonical one). Published and retracted with the adapter as one unit; `info`/`config` refreshed on reconfigure |
| `/v/test/` | Test-only operations and fixtures (separate from `/v/ops/`) |
| `/v/config/` | Public venue configuration (reserved; not yet populated) |

#### `/v/info/` contents

| Path | Type | Source |
|------|------|--------|
| `/v/info/name` | string | venue config `name` |
| `/v/info/did` | string | venue keypair |
| `/v/info/version` | string | jar manifest / `pom.properties` |
| `/v/info/started` | long (epoch ms) | `System.currentTimeMillis()` at boot |
| `/v/info/url` | string | the venue base URL (`baseUrl`, else derived from `hostname`/`port`; no trailing slash) — so an agent can tell a human where the venue is |
| `/v/info/protocols` | array of strings | enabled protocol handlers (e.g. `["rest","mcp","a2a","dlfs-webdav"]`) |
| `/v/info/adapters/<name>` | map | per-adapter record: the framework's `{name, description, kernel, module?, operations: [catalog paths]}` (invocable operations only — `v/ops/`, `v/test/ops/`; agent templates etc. excluded) merged with whatever the adapter publishes through `AAdapter.info()` — its own facts in its own shape, refreshed after every reconfigure. E.g. `dlfs` publishes `webdav: {enabled, url?, path?, windows?}` (`windows` = the UNC form the Windows WebDAV redirector wants — append a drive name to map one drive). Only *enabled* adapters appear |
| `/v/info/modules/<name>` | map | per-module summary for loaded venue modules: `{name, path, sha256?, adapters: [names]}` |

A single `covia:slice v/info` round trip gives an agent or tool a complete venue introspection view.

### `/v/` names the venue's own data

`n/`, `c/` and `t/` name places in the caller's own data, picked by the request's agent, session or job. `/v/` names a fixed user's data, the venue's, whoever is calling: `v/ops/json/merge` shows `<venue-DID>/w/global/ops/json/merge` whether Alice, Bob or an anonymous client reads it. A `/v/` path is resolved from the venue's user (GRID_LATTICE_DESIGN §4.6). The view is every request's own, so `<venue-DID>/v/…` names no place.

### Access control

`/v/` is the venue's public read-only view, under its own policy rather than stored UCAN proofs:

| Operation | Caller | Result |
|-----------|--------|--------|
| Read `/v/...` (any sub-namespace) | Any principal on the venue, whatever its caps | Allowed |
| Change `/v/...` | Anyone, the venue included | Refused (`CoviaAdapter.VIEW_READ_ONLY`) |
| Change `<venue-DID>/w/global/...` | The venue, or a principal it granted | Allowed; `/v/` shows the change |

Engine code writes the catalog directly at startup; the MCP adapter's venue-scope tools are written to the venue's `w/global` by the venue. There is **no UCAN issued at startup** for public reads; the policy is intrinsic to the namespace.

User `/o/` capability semantics are unchanged from GRID_LATTICE_DESIGN §6.

**Implication: `/v/` is exclusively the public namespace.** Anything the venue wants private (admin secrets, audit logs, internal config) lives elsewhere — in the venue user's `/s/`, `/j/`, or `/w/` (without the `global/` sub-key). `/v/` is by definition the venue's public bulletin board.

---

## 4. Resolution

### Universal resolution principle

Any operation argument that accepts a lattice address — `path`, `from`, `ref`, `source`, `operation` — accepts every resolvable lattice form. Resolution is performed by a single canonical resolver (`Engine.resolvePath`) used by all lattice read-side ops. Content arguments use the related `Engine.resolveContent` seam described below; it adds file and DLFS providers to these forms.

| Form | Example | Meaning |
|------|---------|---------|
| Bare hex hash | `abc123def456...` | Content-addressed lookup; equivalent to `/a/<hash>` |
| Explicit `/a/<hash>` | `/a/abc123...` | CAS lookup |
| User namespace path | `o/merge`, `w/notes`, `g/alice/state` | Caller's own lattice region |
| DID-qualified user path | `did:key:zAlice…/w/notes`, `did:key:zAlice…/g/Manager` | The named local user's physical lattice region, subject to capability checks |
| Context-rooted prefix | `n/notes`, `t/draft`, `v/ops/json/merge` | Resolved from the component the request names (GRID_LATTICE_DESIGN §4.5, §4.6) |
| Adapter view | `x/<adapter>/...`, `did:key:zAlice…/x/<adapter>/...` | The active adapter's view for the caller, or for the named principal |
| Callable path | `x/callable/guestbook`, `did:key:zAlice…/x/callable/guestbook` | Read-side: the callable's entry in its owner's view. Invocation-side: the operation that calls the callable, for a request that may call it ([CALLABLES.md](CALLABLES.md#invoking-a-callable-by-its-path)) |
| DID URL (hash) | `did:key:z6Mk…/a/<hash>`, `did:web:venue.host/a/<hash>` | Asset as published by a principal — self-verifying. Read-side: local copies only. Invocation-side: a local copy if held, else a hash-verified metadata fetch from the publishing venue (`did:web` only) |
| DID URL (named) | `did:web:venue.host/v/ops/json/merge` | Catalog binding maintained by the publishing venue — mutable, trusted at fetch time. Invocation-side only: name → id resolved at the publisher, then the same hash-verified definition fetch. The job record carries the resolved hash |

A read-side argument never needs to know "is this a hash or a path or a DID?" — the resolver figures it out. Access is checked before the value is read: a path is read as data where it lives, as the component that owns it allows, and a content-addressed reference as an asset (GRID_LATTICE_DESIGN §4.6). The grammar of paths is in GRID_LATTICE_DESIGN §3.

> **Not accepted: the `adapter:op` dispatch string.** An operation's
> `operation.adapter` field (e.g. `test:echo`, `covia:write`) is the adapter's
> internal dispatch concern, **not** an invoke reference — `POST /api/v1/invoke`
> with `{"operation":"test:echo"}` fails with *"Cannot resolve operation"*.
> Reference an operation by one of the resolvable forms above: its hash, its
> catalog path (`v/ops/<adapter>/<op>`, e.g. `v/ops/covia/write`), a pin
> (`o/…`), a callable's path, or a DID URL. **Test operations live under
> `v/test/ops/`** — the echo test op is `v/test/ops/echo`, not
> `v/ops/test/echo`.

### Argument classification

Op arguments fall into two classes:

| Class | Acceptable forms | Used by |
|-------|------------------|---------|
| **Resolvable address** (read-side) | Any of the lattice forms above | `covia:read path`, `covia:list path`, `covia:slice path`, `covia:inspect path`, `covia:copy from`, `asset:get ref`, `asset:pin ref`, `grid:run operation` |
| **Content reference** (read-side bytes) | Any asset/lattice form above, plus `file://<root>/<path>`, `dlfs/<drive>/<path>`, and `<ownerDID>/dlfs/<drive>/<path>` | `asset:content ref`; `file:write`, `file:append`, `dlfs:write`, `dlfs:append`, and `vault:write` `contentRef`; `archive:list` and `archive:extract` `contentRef` |
| **Mutable target** (write-side) | Writable lattice paths: `o/...`, `w/...`, virtual writable namespaces (`n/`, `t/`, `c/`, and adapter-permitted `x/<adapter>/...`); `s/NAME` permits whole-record deletion only. Physical paths and extension views also accept owner-scoped DID URLs when authority permits the mutation | `covia:write path`, `covia:append path`, `covia:delete path`, `covia:copy to` |

A write-side argument is constrained because you can't write to a content-addressed location (`/a/` is hash-determined), to a read-only view (`/v/`, through which nothing changes), or to another user's namespace without UCAN delegation.

### The resolution chain

`Engine.resolvePath(ref, ctx)` walks the following steps in order:

1. **Bare hex hash** → fetch from CAS
2. **`/a/<hash>`** → fetch from CAS
3. **DID URL naming an asset** (`did:.../a/<hash>`) → a local copy only; `resolvePath` never touches the network
4. **Lattice path** → the value there, resolved from the component the request names ([GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md) §4.6): a path with an owner DID (`did:.../w/...`, `did:.../g/...`) through that local user, `<owner-did>/x/<adapter>/...` through that owner's adapter view under normal delegation checks, `/v/<path>` through the venue's globals, `/n/`, `/c/` and `/t/` through the request's execution scopes, and any other path, such as `/o/<name>` or `w/...`, through the caller's own data

The resolver returns the **literal value** at the resolved location. It does NOT chase references, follow indirections, or interpret the value in any way. It is a single-step navigation primitive. A path that names no place data could be, such as `wrok/notes`, resolves to nothing here; the covia read operations refuse it.

**A leading slash changes nothing.** Every form above resolves identically with or without one: `/v/ops/json/merge` is the same as `v/ops/json/merge`, and `/w/notes` the same as `w/notes`, so the `/v/`, `/o/`, `/a/` notation used throughout this document and the bare `v/`, `o/`, `a/` forms are interchangeable ([GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md) §3.2).

**Ids are hex.** A job, task, session, event or asset id given as text is hex digits, with or without a leading `0x`. In a path or an asset reference nothing else counts as the id: whitespace around it makes it a different name.

### HTTP and SDK asset resolution

One exact asset reference is resolved through one API, regardless of its form:

```text
GET /api/v1/assets/<ref>   metadata
GET /api/v1/content/<ref>  content bytes
```

The reference is the complete wildcard tail and may contain any number of path segments. SDKs URL-encode each segment and remove only the optional leading slash (`/w/x` and `w/x` are the same lattice address). `assets/content/<ref>` is intentionally not an alias because it collides with metadata lookup for a reference beginning `content/`. Metadata responses carry the resolved immutable CAD3 hash in `ETag`; the reference remains the address the caller supplied. Thus an SDK asset has two distinct facts: its `reference` (for example `v/ops/json/merge`) and its immutable `id`/hash for the value currently found there.

**Content-addressed forms are caller-relative, not global.** A bare hash or `a/<hash>` names the asset in the *requesting caller's* own `a/` namespace, exactly as `<callerDID>/a/<hash>` would. Covia has no global lookup by hash: the same bytes registered by two principals are two records, each readable only under its owner's authority. So `GET /api/v1/assets/<hash>` returns 404 for a hash registered by someone else, or for an anonymous request. To read another owner's asset, address it explicitly as `<ownerDID>/a/<hash>` (presenting a UCAN grant unless the owner is public), and to read the venue's own catalog use `<venueDID>/a/<hash>` or `?namespace=venue`. Clients must therefore not cache a bare hash as a venue- or caller-independent reference; the fully qualified `<ownerDID>/a/<hash>` form is the portable one.

`GET /api/v1/assets` is a venue-CAS listing, not a named-catalog listing. Its `items` are fully qualified `<venue-DID>/a/<hash>` references so every returned item can be passed directly to the resolver without changing owner. `GET /api/v1/assets?scope=own` lists the caller's CAS and supplies both the bare hash (`id`) and fully qualified owner address (`ref`); with `expand=metadata` each item also carries its `metadata`. Named catalogs are enumerated by their lattice paths (`v/ops`, `v/skills`, `v/agents/templates`, and adapter-owned views), retaining those paths through detail lookup. No hash-to-path reverse lookup exists: one immutable value may be mounted at zero, one, or many paths.

Metadata and bytes deliberately have different domains. `assets/<ref>` requires the reference to resolve to asset metadata. `content/<ref>` calls `Engine.resolveContent` and accepts either an asset reference or a raw storage-provider reference. Consequently a `file://tmp/report.pdf` or `dlfs/docs/report.pdf` content request can succeed while the corresponding `assets/...` request returns 404: the file has bytes, but it is not an asset until metadata points to or snapshots it.

Because strict HTTP servers reject the empty URI path segment in the literal text `file://`, its path-safe spelling is `file:/<root>/<path>` (for example `GET /api/v1/content/file:/tmp/report.pdf`). It resolves identically to canonical `file://<root>/<path>`; the Java SDK performs this transport conversion automatically. Operations and returned capability/resource references continue to use canonical `file://`.

The operation surface follows the same split:

```text
asset:get      {ref}         -> metadata
asset:content  {ref}         -> Blob bytes + contentType when known
file/dlfs/vault write|append  {contentRef} -> stream those bytes
archive:list|extract          {contentRef} -> consume those bytes as an archive
```

`id` remains a compatibility alias for `asset:get` and `asset:content`; `path`/`id` remain compatibility aliases for `asset:pin`; `asset` remains a compatibility alias for the content-consuming file, DLFS, Vault, and archive operations. New callers should always use `ref` and `contentRef`.

Content type is carried independently of the bytes. For assets, `metadata.content.contentType` is canonical, with the historical top-level `metadata.contentType` accepted as a fallback. File and DLFS providers infer a MIME type from the filename. The HTTP content API writes it to `Content-Type`; `asset:content` returns it as `contentType`. Unknown types remain valid binary content and use the HTTP fallback `application/octet-stream`.

`Engine.resolveAsset(ref, ctx)` is a thin composition: `Asset.fromMeta(resolvePath(ref, ctx))`, plus two invocation-side additions. A callable's path is never read as data there: it resolves to the operation that calls the callable for a request that may call it, and to nothing for any other, which is then refused as any reference that resolves to nothing is ([CALLABLES.md](CALLABLES.md#invoking-a-callable-by-its-path)). And a remote DID URL reference whose definition is not held locally is **fetched** from the publishing venue — metadata only. A reference is remote when this venue does not host its owner (`Engine.isRemote`). One it hosts (its own `did:key` or `did:web`, a user it keeps a record for, or an agent of one) is looked up in this venue's state alone, found or not, and is never fetched (`Engine.isRemoteDefinition`). For a hash reference (`did:web:…/a/<hash>`) the fetch is verified to hash to the requested id; for a named catalog reference (`did:web:…/v/ops/…`) the name is first resolved to an id *at the publisher* (the one step taken on the namer's word — names are mutable bindings), then the definition travels over the same hash-verified path. It returns an `Asset` if the resolved value is a map with an `operation` field, and `null` otherwise. Op-invocation paths (`grid:run`, agent loop) call `resolveAsset` and expect a non-null result; if the resolved value isn't asset-shaped, the op fails explicitly with "operation not found".

**References denote definitions, never execution sites.** A DID prefix says where a definition can be *fetched from*; whatever is invoked with it executes on the venue that accepted the invoke, as an ordinary local job with local adapters and context. Cross-venue *execution* is always explicit — `grid:run` / `grid:invoke` with a `venue` argument — and produces a job record on each venue: one on the delegating venue for the grid op it accepted, one on the executing venue for the invoke *it* accepted. A definition fetch is a read and creates no job anywhere. (Semantics pinned by `RemoteAssetFetchTest` and `RemoteOperationTest`.)

### Resolution error handling — absence vs failure

Resolution distinguishes a **genuine absence** from an **operational failure**, and never lets one masquerade as the other (#174):

- **Absence is `null`.** A reference that does not resolve — a local miss, or a remote `did:web` reference whose publisher is *reachable but holds no such asset / does not bind the name* — returns `null`. This is an expected outcome; callers handle it. On the invoke path it becomes an explicit **"operation not found"** (`NotFoundException`, HTTP 400). `resolvePath` never touches the network, so it never fails operationally — its misses are always genuine absences.
- **Operational failure throws.** When a remote fetch fails for an operational reason — the venue is **unreachable**, returns an **error**, the venue reference is **malformed**, or it returns **metadata that fails the content-addressing check** — `resolveAsset` / the fetch family throw a `RemoteFetchException` naming the venue. A down venue is *not* a missing operation.

**Where the error surfaces** follows one rule: `null` is fine wherever absence is expected; the error is raised where the result is *used* for something that can't work with absence.

| Caller | On operational fetch failure |
|--------|------------------------------|
| Direct invoke of a `did:web` op | HTTP **502** (an upstream fetch failed, not a 404), no job created |
| Job-aware adapter (e.g. `agent:create` resolving a remote `definition`) | the **job fails** cleanly with the message (via the adapter's exception→`job.fail`), never orphaned |
| `asset:pin` / `asset:get` of a remote ref | the op fails with the meaningful message |
| Aggregate assembly (`config.context` entries) | **caught and degraded visibly** — the one unreachable ref is skipped / marked unavailable; the rest of the turn proceeds |
| An agent's tool on another venue | not fetched to build the tool list; fetched when the agent calls it, and a failure is that call's error result |

This is why remote fetch can throw without breaking speculative resolution: the multi-form `resolvePath` chain is local-only, and the network is touched exclusively for an *explicit* `did:web` reference to another venue on the invocation/adoption path — where an operational failure is genuinely the answer, not an absence to fall through.

> Known limitation: `VenueHTTP.getAsset` (covia-core) currently folds a remote **5xx** into `null` before the Engine sees it, so a *reachable-but-errored* venue is not yet distinct from a 404 end-to-end. Unreachable / malformed / integrity failures are all distinguishable today; the 404-vs-5xx client split is a separate covia-core follow-up.

### No reference indirection

There is no `{ref: ...}` convention or any other "follow this pointer" data shape. The resolver does not interpret values; values are values. If a user wants `/o/<name>` to behave like a redirect to a venue op, they either:

- **Snapshot it** with `covia:copy from=v/ops/json/merge to=o/merge` — the copy is independent inline metadata.
- **Build a one-step orchestration** that delegates to the venue op:
  ```json
  {
    "name": "My merge proxy",
    "operation": {
      "adapter": "orchestrator",
      "steps": [{ "op": "v/ops/json/merge", "input": ["input"] }],
      "result": [0]
    }
  }
  ```
  This is a real operation the user composed. The orchestrator dispatches to the venue op at run time, so the user gets live tracking of upstream changes. No special resolver behaviour involved.

The "live alias" use case is therefore expressible as a regular operation, not as a resolver special case. This keeps the core resolution path simple and explicit.

### No fallback between namespaces

A reference like `o/merge` (with no leading `/v/`) resolves to the **caller's own** `/o/merge`. There is **no automatic fallback** from caller's `/o/` to `/v/ops/`. To call a venue default, the caller writes the explicit reference: `v/ops/json/merge`, or pins it in their own `/o/` as `{"ref":"v/ops/json/merge"}` (live alias) or via `asset:pin` (frozen by hash).

**Why no fallback?**

1. **Honest semantics.** `covia:list o` returns exactly what's in the caller's `/o/`, with no synthetic merging. A user who has pinned nothing sees an empty list — and they know to look at `/v/ops/` for venue defaults.
2. **No shadowing surprises.** A user's pin can never accidentally hide or be hidden by a venue default with the same name, because they live in different namespaces.
3. **Federation parity.** Resolving `did:web:other.host:v/ops/json/merge` works the same way as resolving `v/ops/json/merge` locally. The path structure is the same; only the DID prefix differs.

---

## 5. Entry shape

Each entry in `/v/ops/` is **full asset metadata** — the same JSON the adapter installs via `installAsset`, stored inline at the catalog path. **The catalog entry IS the asset.** It is not a descriptor pointing at one.

```json
{
  "name": "JSON Merge",
  "description": "Deep-merges a vector of maps using RFC 7396 semantics.",
  "creator": "Covia",
  "operation": {
    "adapter": "json:merge",
    "input":  { "type": "object", "properties": { "values": { "type": "array" } } },
    "output": { "type": "object", "properties": { "result": { "type": "object" } } }
  }
}
```

### Argument defaults (`operation.default`)

Any operation may declare `operation.default`: a map of argument values
merged **under** the caller's input at dispatch. Caller-supplied values
always win, and default values may be any type (strings, numbers, booleans,
arrays, objects). The merge is shallow (top level) and applies to map
inputs only — a scalar input passes through untouched; a null input becomes
the defaults map.

```json
{
  "name": "Report Covia Bug",
  "operation": {
    "adapter": "mcp:tools:call",
    "remoteToolName": "create_issue",
    "server": "https://mcp.github.example",
    "default": { "owner": "covia-ai", "repo": "covia" },
    "input": { "type": "object", "properties": { "title": {"type": "string"}, "body": {"type": "string"} } }
  }
}
```

Defaults are applied once, in `JobManager` at the dispatch point shared by
`invokeOperation` and `invokeInternal` — before capability gates are armed
and before the job record is written, so gates rule on and the job records
the **effective** input. Every adapter gets the behaviour uniformly.

Defaults are **purpose-shaping, not policy**: a caller can override any
default. When a value must be constrained, use a capability gate
(`UCAN.md` §3.3). Don't put credentials in defaults — they persist plainly
on the lattice; credentials belong in `auth` fields or the secret store.

### Why inline metadata at the catalog path

1. **Single round trip for invocation.** `grid:run v/ops/json/merge` reads the metadata and dispatches. No follow-up fetch to retrieve schemas.
2. **Single round trip for discovery.** `covia:read v/ops/json/merge` returns everything an agent or tool needs to render a catalog entry. `covia:slice v/ops` paginates over full entries.
3. **Asset identity is recoverable.** No separate `ref` field needed — the canonical encoding of the inline map IS the asset's CAD3 ID by definition. Content addressing working correctly.
4. **Storage cost is essentially zero.** The metadata is structurally shared with the immutable copy in the venue-level asset CAS — same Merkle subtree, two parents in the lattice tree.

### Dual storage

Primitive metadata exists in **two lattice locations**:

| Where | Purpose | Mechanism |
|-------|---------|-----------|
| `venueState.assets()` — venue-level CAS | Content-addressed lookup by CAD3 hash | `engine.storeAsset(metaString, content)` writes here. A top-level asset cursor, separate from any user namespace. |
| `<venue-DID>/w/global/ops/<catalogPath>` | Named lookup via `/v/ops/<catalogPath>` | The materialiser writes the same metadata as inline content under the venue user's workspace, reachable via the `/v/` resolver. |

These are two distinct lattice locations that hold equivalent content. Lattice structural sharing means the underlying Merkle tree is shared — the storage cost of having both is a few extra map entries pointing into the same subtree, not a duplicated copy of the bytes. The `/v/ops/` entry's canonical encoding hashes to the asset's CAD3 ID, so a client that wants to fetch the canonical asset can do so via the existing CAS.

### User pin entry shape

A `/o/<name>` entry is a value the resolver returns literally. There is **one shape** for an entry to be callable as an operation: a map with an `operation` field. The resolver does not chase references, follow string aliases, or interpret values in any way other than navigating to them. `grid:run o/<name>` calls `Asset.fromMeta` on the literal value; if the value isn't a map with an `operation` field, the call fails explicitly.

```json
{
  "name": "JSON Merge",
  "description": "...",
  "operation": {
    "adapter": "json:merge",
    "input":  { "type": "object", "properties": { "values": { "type": "array" } } },
    "output": { "type": "object", "properties": { "result": { "type": "object" } } }
  }
}
```

Other map shapes, strings, vectors, scalars — all valid lattice data, but not callable as operations. They're readable via `covia:read` but `grid:run` will reject them.

### Creating user pins

Two ways for a user to populate `/o/<name>` with a callable operation:

| Intent | Op call | Stored at `o/<name>` |
|--------|---------|----------------------|
| Snapshot a venue op | `covia:copy from=v/ops/json/merge to=o/merge` | Full operation metadata, identical to the source at copy time |
| Custom inline op | `covia:write path=o/my-pipeline value={"name":"...","operation":{"adapter":"orchestrator","steps":[...]}}` | The map you wrote |

Both produce the same shape: a map with an `operation` field. Each call's intent is obvious from the call alone.

### "Live alias" via orchestration

A user who wants `/o/merge` to track a venue op live (rather than as a frozen snapshot) writes a one-step orchestration that delegates to the venue op:

```
covia:write path=o/merge value={
  "name": "My merge alias",
  "operation": {
    "adapter": "orchestrator",
    "steps": [
      { "op": "v/ops/json/merge", "input": ["input"] }
    ],
    "result": [0]
  }
}
```

This is a regular orchestration. When invoked, the orchestrator dispatches to whatever `v/ops/json/merge` currently is, so the user gets live tracking. There is no special "alias" concept in the resolver — aliasing is just a small orchestration pattern.

### Strict step-output validation

Set `operation.strict: true` to validate every step result against the output
schema declared by that step's operation. A step may instead opt in alone with
`strict: true`. The orchestration-level flag also retains the normal operation
meaning of validating the orchestration's own input against its input schema.

Strict step validation resolves the target operation metadata before submitting
the child job. Resolution and invocation use the same target: the local venue
when the step omits `venue`, or the connected remote venue when it supplies one.
The caller therefore needs read authority over the definition
([GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md) §4.6) as well as `invoke`
authority for each strict step. Missing, unreadable, or operationally unresolvable metadata fails
the step before it can apply side effects. If the resolved operation declares no
output schema, there is no output constraint to enforce.

### Ordered foreach steps

A step may invoke the same operation once for every element in a Convex
`ADataStructure` and collate the outputs into an ordered vector:

```json
{
  "op": "v/ops/example/enrich",
  "foreach": {
    "in": ["input", "records"],
    "maxConcurrency": 4
  },
  "input": {
    "record": ["item"],
    "position": ["index"]
  }
}
```

`foreach.in` uses the normal orchestration binding grammar and participates in
dependency discovery. `["item", ...]` selects from the current element;
`["index"]` is its zero-based ordinal. These bindings are valid only in that
foreach step's `input`.

All `ADataStructure` values use their standard `count()` / `get(long)`
interface. Vectors, lists and sets yield their elements. Maps and indexes yield
their `MapEntry` elements, which have the vector shape `[key, value]` and can be
addressed with `["item", 0]` and `["item", 1]`. Output order always matches
input iteration order, regardless of completion order. An empty input succeeds
with `[]`; any value that is not an `ADataStructure` fails before a child job is
started.

Each iteration is a normal tracked operation invocation and therefore passes
through the same authorization gate as a non-orchestrated call. The venue
limits fan-out and concurrency through `adapters.orchestrator.maxItems` and
`maxConcurrency` (see `CONFIG.md`). Child inputs and invocation requests are
issued serially by the loop scheduler; concurrency applies to child jobs already
in process. On the first observed item failure the loop stops admitting new
work, lets already-running items finish, fails without publishing a partial
output, and does not release dependent steps.

### Frozen versions via content addressing

A user who wants a specific version of a venue op (one that doesn't change if the venue updates the catalog) uses `covia:copy` and verifies the hash with `asset:pin` if needed:

```
covia:copy from=v/ops/json/merge to=o/merge
{ref, id} = asset:pin ref=o/merge    # returns the DID URL and CAD3 hash
```

The hash is the version identifier. If the user wants to confirm they have a specific version, they compare the returned hash against an expected value.

---

## 6. Discovery

There is **no special-case discovery API**. The catalog is the lattice; you read it with the lattice ops.

### MCP exposure

MCP `tools/list` identifies each advertised tool's operation reference in the
standard tool `_meta` extension map (#558):

```json
{"name": "agent_history", "_meta": {"ai.covia/operation": "v/ops/agent/history"}}
```

The value is the exact venue-relative reference in the MCP dispatch registry,
not a path inferred from the tool name or an asset hash. Clients can join it to
the same venue's catalog to identify MCP-exposed operations. It reflects
`mcp.includeAdapters`, `mcp.includePathPrefixes` and the active adapter set;
disabled or excluded tools are not listed. Older venues may omit this metadata:
treat absence as unknown, not as evidence that an operation is unavailable.

This is runtime discovery metadata, not part of the immutable operation asset.
Exposure binds a direct tool; it grants no authority over the resources the
operation uses. Those resource checks still apply, without a blanket `invoke`
requirement for a bound tool. Generic REST/native invocation additionally
checks `invoke` on the requested reference and remains subject to its own checks
and operation restrictions, independently of MCP exposure.

A `tools/call` that the venue accepts and that then fails answers a tool result
marked `isError`. Its text is the failure's reason, or, for a fault, the
report of the scope it happened in, naming whose code it was and the
exception's type ([ERRORS.md](ERRORS.md#scopes)). A malformed request or an
unknown tool answers a JSON-RPC error instead.

### Lattice primitives

A small fixed set of primitives covers all interaction with operations and the catalog. Read-side ops (left column) accept any resolvable address per §4. Write-side ops (right column) require a writable mutable path.

#### `covia:` — lattice CRUD

| Op | Args | Reads from | Writes to | Returns | Purpose |
|----|------|-----------|-----------|---------|---------|
| `covia:read` | `path` | Any resolvable path | — | The value | Read a value at a path |
| `covia:list` | `path`, `limit?`, `offset?` | Any resolvable path | — | Structure summary | Describe the structure at a path |
| `covia:slice` | `path`, `limit?`, `offset?` | Any resolvable path | — | Paginated entries | Read a paginated chunk of a collection |
| `covia:inspect` | `path`, `budget?` | Any resolvable path | — | Rendered JSON5 | Budget-controlled rendering for unknown structures |
| `covia:write` | `path`, `value` | — | Mutable path | — | Store a literal value at a mutable path |
| `covia:copy` | `from`, `to` | Any resolvable path | Mutable path | — | Duplicate a value from one path to another (server-side) |
| `covia:append` | `path`, `value` | — | Mutable path (vector) | — | Append to a vector |
| `covia:delete` | `path` | — | Mutable path | — | Remove a value at a path |

#### `asset:` — content-addressed assets

| Op | Args | Reads from | Writes to | Returns | Purpose |
|----|------|-----------|-----------|---------|---------|
| `asset:pin` | `ref` | Any resolvable metadata path | `/a/` (caller's CAS) | `{ ref, id }` | Snapshot a value into the content-addressed namespace; returns the caller's DID URL and CAD3 hash |
| `asset:store` | `metadata`, `content?`, `contentText?` | — | `/a/` (caller's CAS) | `{ ref, id, stored }` | Create an asset from raw metadata plus optional content bytes |
| `asset:get` | `ref` | Any resolvable metadata path | — | `{ ref, exists, value }` | Read asset metadata |
| `asset:content` | `ref`, `maxSize?` | Any content reference | — | `{ ref, exists, hasContent, contentType?, value? }` | Read bytes from an asset, file, DLFS path, or other content provider |
| `asset:list` | `limit?`, `offset?` | Caller's `/a/` | — | Asset summaries | List assets in the caller's CAS |

#### `grid:` — operation invocation

`grid:run` and `grid:invoke` look up their `operation` argument under the
caller's authority. They need `invoke` on that target reference or a containing
tree, not merely permission naming the grid wrapper. The chosen operation
independently checks its resource authority. A directly exposed tool for that
same operation needs only its action authority; the difference is arbitrary
reference lookup, not whether execution creates a Job.


| Op | Args | Returns | Purpose |
|----|------|---------|---------|
| `grid:run` | `operation`, `input`, `venue?`, `authenticateAs?` | Job result | Run an operation; wait for completion |
| `grid:invoke` | `operation`, `input`, `venue?`, `authenticateAs?` | Job status | Submit and return immediately |
| `grid:jobStatus` | `id`, `venue?`, `authenticateAs?` | Job record | Compatibility entry point; prefer `job:status` |
| `grid:jobResult` | `id`, `venue?`, `timeout?`, `authenticateAs?` | Output | Compatibility entry point; prefer `job:result` |

All four operations select the execution or observation venue in the same way:
an input `venue` overrides `operation.venue` in the operation definition; when
both are absent, the target is local. A provided `venue` must be a string,
including in the definition. Other types, including explicit null, are rejected
instead of falling back to another target. Remote strings name an absolute
HTTP(S) URL or a routable DID. Remote authentication is explicit, as described
in [UCAN.md](UCAN.md#43-presentation).

`grid:invoke` returns the invoked Job's snapshot on the execution venue,
possibly already terminal. Its `id` is the destination Job's ID, not the ID of
a grid wrapper on the submitting venue. Retain that ID, execution venue and
authentication mode for subsequent Job operations. Remote submission starts no
background observation. Submission success does not imply execution success;
inspect the returned status. A Job's output can itself be another handle if
that is what the invoked operation returns.

Use `job:status` to inspect existing work and `job:result` to await its output;
the complete surface, including controls and compatibility differences, is in
[JOBS.md](JOBS.md#canonical-operation-and-tool-surface). Repeating either grid
submission operation starts new work. A timeout waiting for an existing Job
does not justify resubmitting it.

Each op has a single purpose. None has a mode flag. Two-path operations (`covia:copy`) use `from` and `to` to make direction explicit; single-path operations use `path`. Every read-side argument accepts the universal resolution chain from §4.

### From a user's perspective

```
# What have I pinned in my own /o/?
covia:list path=o

# Page through it with full details
covia:slice path=o offset=0 limit=50

# Read details about one entry
covia:read path=o/my-favourite-op

# What does the venue offer as defaults?
covia:list path=v/ops

# Walk the venue introspection
covia:list path=v/info
covia:read path=v/info/version
covia:read path=v/info/adapters/json

# Snapshot a venue op into your own /o/
covia:copy from=v/ops/json/merge to=o/merge

# Get the immutable reference and hash of what you just copied
{ref, id} = asset:pin ref=o/merge

# What about a remote venue?
covia:list path=did:web:other.venue:v/ops

# Snapshot a remote venue op
covia:copy from=did:web:other.venue:v/ops/some-op to=o/their-op

# Snapshot remote metadata into your own CAS
{ref, id} = asset:pin ref=did:web:other.venue:v/ops/some-op

# What about another user on this venue?
covia:list path=did:web:this.venue:u:alice/o
```

All examples use the same primitives, parameterised by path. Pagination, federation, and cross-user discovery are uniform.

### From an agent's perspective

Agents that declare these tools (or opt into the default pack with `defaultTools: true`, which carries `covia_inspect`, `covia_read` and `covia_list`) have the lattice read primitives available for discovery — **no discovery-specific tools needed.** When granted, the agent system prompt includes a one-line hint:

> Operations live in `/v/ops/` (venue defaults) and your own `/o/` (your pins). Adapter info lives in `/v/info/adapters/`. Use `covia:list` to discover, `covia:read` to read details.

---

## 7. Initialisation

`/v/ops/` and `/v/info/` are populated at startup, after each adapter has registered its primitives. The venue user record (the user record keyed by the venue's own DID) is the host for `/v/` data and is ensured to exist before adapter registration runs.

### Lifecycle

```
Engine startup:
  1. Adapters register and install their primitives, in memory
     for each adapter:
       adapter.install(engine)
         # Adapter calls installAsset(catalogPath, resourcePath) for each primitive.
         # installAsset records the immutable metadata under its hash and the
         # catalog declaration; nothing is written until step 2.

  2. Write every adapter and the bootstrap snapshot in one venue transaction
     for each adapter, in a subtransaction of its own:
       store its installed assets in the venue's :assets
       for each catalog declaration:
         write and read-validate its full v/... path in the draft
       write its v/info/adapters and v/adapters/<name> records
       # An adapter whose writes fail leaves none of them and is failed;
       # the venue starts without it.
     write and read-validate v/info/name, did, version, started, protocols, modules

  3. Commit the transaction
     # This is the only visibility point. A failure outside an adapter's
     # writes discards the draft and leaves the live venue state unchanged; a
     # concurrent change rebuilds the snapshot on the new state.

  4. Connect config-declared MCP servers
     # External connection side effects happen after lattice publication.
```

The materialisation step is **re-run on every startup** and is idempotent (modulo `started`, which legitimately reflects the current boot time): same adapters and same config produce the same paths. It uses direct lattice cursor writes, not operation invocation, so bootstrap creates no Jobs. There is no parallel catalog representation: the transaction's draft is both the build target and the value being validated.

### `installAsset` API

Adapters explicitly declare their catalog path. The dispatch string `operation.adapter` is opaque; the venue does not parse it for naming.

```java
installAsset("json/merge", "/adapters/json/merge.json");
```

The catalog path is the first argument; the asset definition resource path is the second. Adapters choose any path structure they like, subject to the validation rules below.

### Validation rules

The venue validates the catalog path before writing. A path is valid if and only if:

- It is a non-empty `/`-separated string of segments
- Each segment matches `^[a-z][a-z0-9-]*$` (lowercase alphanumeric + hyphens, must start with a letter)
- No segment is `.` or `..`
- No two adapters install at the same `/v/ops/<path>` (duplicates rejected at startup with a clear error)

Invalid paths are skipped with a startup warning. The asset still exists in `/a/<hash>` and remains callable by hash, but does not appear in the catalog.

### Compositions and example assets

Example orchestrations and demo assets — assets whose `operation.adapter` is just a bare adapter name with no sub-op (e.g. `"orchestrator"` for an orchestration) — are **not primitives** and do not appear in `/v/ops/`. A separate method installs them:

```java
installExampleAsset("/asset-examples/google-search.json");
```

This stores the asset in the venue CAS (so it's still discoverable by hash) but does not write it to `/v/ops/`. Users can pin examples under their own `/o/` if they want named access.

### Test operations

The `test:` adapter installs ops at `/v/test/ops/<path>` instead of `/v/ops/test/<path>`. This puts test ops in their own sub-namespace under `/v/test/`, hidden by default from `/v/ops/` listings while remaining callable via the explicit path. Clients that want test ops know to look there.

A separate `installTestAsset(catalogPath, resourcePath)` method writes to `/v/test/ops/` instead of `/v/ops/`. The `test:` adapter uses this exclusively.

Test models follow the model asset pattern ([MODELS.md](./MODELS.md)) in the same sub-namespace: `installTestModel(catalogPath, metadata)` writes to `/v/test/models/`, out of the `/v/models/` catalog. The test LLM `v/test/ops/llm` is their provider: its default model is `test-default`, and `v/test/models/test-default` and `v/test/models/test-other` call it with those models. Asked to report the call it received, it replies with that call's input as JSON, without the messages and tools.

---

## 8. Capability model

`/v/` access is decided by the view's own policy, not by stored UCAN proofs. The catalog behind it is the venue user's `w/global`, under the same owner rule as any user's workspace (GRID_LATTICE_DESIGN §4.6).

| Operation | Mechanism |
|-----------|-----------|
| Read `/v/...` | Of right for any principal. No UCAN required. |
| Change `/v/...` | Refused for everyone, the venue included (`CoviaAdapter.VIEW_READ_ONLY`). |
| Change the catalog at startup | The engine writes the venue's `w/global` directly, in one transaction; no external authorization surface or Job is involved. |
| Change the catalog (operator) | A request as the venue's own DID (JWT signed by the venue keypair) changes `<venue-DID>/w/global/...`, its own data. |
| Change the catalog (anyone else) | Needs a grant from the venue over the path in `<venue-DID>/w/global/`; refused otherwise. |

**No new auth machinery.** No "default proofs" registry and no UCAN issuance at startup: the view's policy lives with the view.

User `/o/` capability semantics are unchanged from GRID_LATTICE_DESIGN §6.

**Admin delegation.** To let an admin change the catalog without sharing the venue keypair, the venue grants them `crud/write` over `<venue-DID>/w/global/` (or a narrower path under it). The admin signs requests with their own keypair, presents the grant as a proof, and writes the `w/global` path; `/v/` shows the change.

---

## 9. Refresh semantics

Registered catalog declarations are re-materialised on every startup. The materialiser replaces `/v/info/adapters/` and `/v/info/modules/` with complete snapshots, so summaries for removed adapters cannot survive a restart.

After the bootstrap snapshot, the same materialiser publishes *single* adapters and modules for the runtime lifecycle (`v/ops/venue/adapter/enable|disable`, `v/ops/venue/module/load|unload` — see `CONFIG.md`, "Runtime adapter lifecycle"). Loading or enabling overwrites existing adapter names and catalog paths: venue authority is the operator's decision. Disabling or unloading removes live introspection and dispatch but deliberately leaves canonical catalog metadata; it may fail at invocation until a later load overwrites it or the operator explicitly deletes it.

The operation and skill catalog namespaces are intentionally updated in place rather than cleared wholesale. Those namespaces may also contain dynamically bridged MCP tools or operator-managed entries that are not adapter bootstrap declarations. Removing an entry is an explicit operator action; bootstrap does not guess what should be deleted.

The refresh does **not** touch `/o/` — user pins are sacred, and a user can pin a stale reference if they want to. If the referenced asset still exists in `/a/` (which content addressing guarantees as long as it is not garbage-collected), the pin still resolves.

---

## 10. Out of scope

- A new COG defining first-class agent definitions and templates as metadata categories.
- Search / indexing over operation catalogs (client-side filter is sufficient).
- Cross-venue capability negotiation (different doc).
- The `/v/config/` sub-namespace (reserved but unused).
- Other potential `/v/info/` fields (`/v/info/peers`, `/v/info/host`, runtime metrics) — added as concrete consumers appear.

---

## 11. Summary

The design adds **one virtual namespace prefix (`/v/`)** and **removes one global registry (`engine.operations`)**, with everything else flowing from the existing lattice primitives:

- `/v/` is a read-only view mapping `/v/<rest>` → `<venue-DID>/w/global/<rest>`. Storage reuses the venue user's workspace; anyone reads through the view, nothing changes through it, and the venue changes its `w/global`.
- `/v/ops/` holds venue-provided operation defaults as inline asset metadata. Catalog entries ARE assets, not descriptors.
- `/v/info/` holds venue introspection: name, DID, version, started time, protocols, and per-adapter summaries.
- `/o/` continues to hold per-user operation pins, unchanged from `GRID_LATTICE_DESIGN.md`.
- Discovery is `covia:list` / `covia:read` / `covia:slice` on either namespace. No special-case discovery API.
- Federation: list `did:web:other.host:v/ops` to discover what a remote venue offers, with the same primitives.

The lattice is the source of truth. Less code, less special-casing, fewer parallel data paths.

## The `model` facet

An LLM operation asset may carry a `model` facet beside its `operation` facet,
declaring facts about the model that change how a prompt must be **shaped** and
**sized** for it:

```json
{
  "name": "Anthropic Chat",
  "operation": { "adapter": "langchain:anthropic", ... },
  "model": {
    "options": {
      "systemMessages": "single",
      "requiresUserMessage": true,
      "cachePrefix": true
    },
    "budget": { "bytes": 400000 }
  }
}
```

These are **declared as data**, so a caller works from the declaration rather
than branching on a provider name in code. The facet and everything in it are
optional: an absent facet means the OpenAI-compatible norm, so a provider only
declares what *differs*.

### `options` — rendering hints

| Option | Meaning |
|--------|---------|
| `systemMessages` | `"multiple"` — separate system messages reach the model in the position they are placed. `"single"` — the API has one system parameter and no system role in the message list: the leading run of system messages becomes that parameter, and each later one reaches the model in place inside a user message, wrapped `[system: …]` unless it is already a labelled element ([AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §3.2.1). `"none"` — as `"single"`, with the leading run folded into the first user message. |
| `requiresUserMessage` | The request is rejected without at least one non-system message (Anthropic's Messages API does this). |
| `cachePrefix` | `false` opts out of retaining `renderedContext` and emitting cache marks; initial context is rendered ephemerally instead. Absent defaults to caching, and a provider may harmlessly ignore the canonical marks. |
| `toolCalling` | `false` declares a model that cannot call tools. The assembler honours it — no tool is presented, no capability notice, no skills index — and `agent:create` warns when an agent declares tools or skills against it. Absent means tool calling is available. |
| `toolCallingByModel` | Tool support varies per model rather than per provider, so it cannot be assumed from the provider alone — where a probe exists (Ollama advertises model capabilities), `agent:create` asks it. |
| `labels` | `"bracket"` (default), `"xml"` or `"header"`: the dialect in which context elements are labelled — `[Label …]` lines, XML-style elements with explicit closing tags, or markdown headings. One renderer applies it; see [AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §1.2. |
| `lateToolResults` | `"message"` (default) or `"tool"`: how the outcome of a tool call that outlasted `toolCallTimeoutMs` is shown when it arrives — a user message from the agent that made the call, or a `tool_call_outcome` tool result. Anything else is the default. See [AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §5.7. |

### `unsupported` and `mayRefuse` — inputs a model cannot take

Each maps an input of the operation to the reason, worded for whoever set it.
A call that gives an input listed under `unsupported` fails with that reason
before anything is sent. One listed under `mayRefuse` is refused by the provider
for some values, so it is sent and the provider answers. Configuring an agent
with either gives a warning ([MODELS.md §5.3](MODELS.md#settings-every-provider-shares)).
A `null` reason in a narrower layer takes back what a wider one says.

```json
"unsupported": { "providerOptions": "Covia's Ollama client has no custom request fields" }
```

### `budget` — context size

`budget.bytes` is an **estimate of the context size appropriate for the model,
in bytes of UTF-8** — what an assembler should target, not the hard window the
provider enforces. Bytes, because bytes are what the venue can count without a
provider-specific tokenizer, and the agent runtime already accounts in bytes; a
`budget.tokens` sibling may follow. The shipped values take 4 bytes ≈ 1 token
and roughly half the advertised input window. `ollama` is deliberately small: a
default Ollama server runs a short context and truncates the prompt head
silently when it is exceeded, so raise it per model once the server is
configured for more. When nothing is declared the runtime falls back to its own
default (`ContextAssembler.DEFAULT_BUDGET`).

### `byModel` — per-model overrides

A provider default is not right for every model it serves: OpenRouter fronts
models of every size, and the models behind one Ollama server vary by an order
of magnitude. `byModel` carries the facet's own shape again, keyed by model id,
layered over the provider level one key deep — `options` and `budget` merge
key-wise, so an override states only what it changes:

```json
"model": {
  "options": { "systemMessages": "multiple" },
  "budget": { "bytes": 128000 },
  "byModel": {
    "google/gemini-3.5-flash": { "budget": { "bytes": 1000000 } }
  }
}
```

Every map is **open**: unknown keys are ignored, so an asset declaring a newer
option stays readable by an older venue. Read it with
`AbstractLLMAdapter.modelProfile(meta, modelId)` for the resolved facet, or the
`modelOptions` / `modelOption` / `modelOptionText` / `modelBudgetBytes`
accessors; `v/ops/langchain/models` reports each provider's facet verbatim
under `model`, alongside its readiness and model list.

### `modelProfile` — the agent's own override

An agent may layer the facet's shape once more in its config, for assembly
facts that are true of *its* use of the model rather than of the model: a
completion-only deployment behind a tool-capable provider, an uncached call
path, a tighter context budget for a cheap agent, or a different label dialect:

```json
"modelProfile": {
  "options": { "toolCalling": false, "cachePrefix": false },
  "budget": { "bytes": 16000 }
}
```

It is layered last — provider level, then `byModel`, then this — with the same
one-key-deep merge, and it speaks to assembly only (`options.toolCalling`,
`options.labels`, `options.lateToolResults`, `budget.bytes`); the provider edge reads the operation's own
facet, so `systemMessages` and its kind are the operation's to declare. Read
the full chain with `AbstractLLMAdapter.modelProfile(meta, modelId, config)`.
`cachePrefix` is also an assembly option; call-level `cache: false` disables the
same projection and marks for that invocation.

The next step in this direction is a model *asset* — the provider operation
specialised to one model, with its own facet and defaults, at
`v/models/<provider>/<id>` — designed in [MODELS.md](./MODELS.md).

Why the asset rather than code: the provider list is operator-extensible and the
facts belong with the thing they describe. A venue that adds a provider declares
its behaviour in the same asset that declares its invocation — see
[AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §2 goal 5.
