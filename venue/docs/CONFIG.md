# Venue Configuration Reference

The complete operator configuration reference for a Covia venue. Values live
in the JSON config passed to `covia.jar` (see `local-dev.json` for the
ephemeral dev shape and the venue-setup skill for persistent personal configs).

## Validation

Core venue configuration is validated completely before storage or the HTTP
listener is opened. A known field with the wrong type, an out-of-range value,
or an unsupported enum value is always a fatal startup error; Covia never
silently substitutes a default for malformed operator intent. Values are read
exactly as written, with no whitespace removed.

Unknown core fields warn by default and are ignored. This keeps a configuration
usable across mixed Covia versions while still making typos visible in operator
logs. Production and CI deployments can reject them:

```json
{
  "strictConfig": true
}
```

At the standalone document root, `strictConfig` validates the server document
and is inherited by every entry in `venues` unless that venue explicitly
overrides it. It may also be set on one venue only. Strictness applies to known
nested core blocks such as `auth`, `rateLimit`, `mcp`, and `rootPage`.
Adapter-specific configuration, file-root names, user bootstrap entries, and
secret names remain extensible rather than being mistaken for unknown Covia
fields.

## Public root page

The built-in Covia server summary is the default `/` page. A venue operator can
replace that public face without changing the API, discovery, or documentation
routes.

Redirect `/` to an operator application:

```json
{
  "rootPage": {
    "redirect": "https://app.example.com/"
  }
}
```

Or serve an operator-owned HTML file:

```json
{
  "rootPage": {
    "file": "/srv/venue-public/index.html"
  }
}
```

Exactly one of `redirect` or `file` is required. Redirects may be absolute
HTTP(S) URLs or same-origin paths beginning with `/`. A file must exist and be
readable at startup; relative paths resolve against the venue process working
directory. It is read for each request so an operator can update the page
without restarting the venue. The built-in diagnostics page remains available
at `/index.html`.

## Persistence

Venue state (lattice, agents, secrets, DLFS) is persisted via Etch store:

```json
{
  "store": "/data/venue.etch",
  "seed": "hex-ed25519-seed"
}
```

- `store`: `"temp"` (default, deleted on exit), `"memory"`, or file path
- `seed`: Ed25519 seed for stable venue identity, as 32 bytes of hex, or read from where the operator keeps it: `{"env": "VAR"}` or `{"file": "/secrets/seed"}`, as for `etch.key` below (a value read from either is trimmed). If omitted with a persistent store, auto-generated and saved to `venue.key` alongside the store file. On POSIX filesystems this raw seed is created with owner-only permissions (`0600`), and existing key-file permissions are repaired on each launch. On non-POSIX filesystems it inherits the platform ACL policy.

### Garbage collection at startup (`etch.gc.onStart`)

Etch is append-only: superseded lattice roots, timeline entries and job
records stay in the file forever, so a long-running venue's store only grows.
Setting `etch.gc.onStart` collects the store **before the venue serves** —
the one moment nothing holds a reference into it, so collection is trivially
safe and the reclaimed space comes back at once:

```json
{
  "store": "/data/venue.etch",
  "etch": { "gc": { "onStart": true } }
}
```

Everything reachable from the root is copied into a new file and checked
(Convex's `exportCheckpoint`), the store is closed, and the new file takes its
place in one rename, with the same access permissions. Before and after sizes
are logged at INFO. Collection needs free disk for what is kept, up to the
current file size, and a filesystem with hard links.

Collection is maintenance and never stops a venue from starting:

| If the start-up is cut short or fails | The venue then runs on |
|---|---|
| while copying, or before the rename | the store as it was; the unfinished copy is removed |
| after the rename | the collected store |

A crash, a power cut or a kill needs no repair: the next start opens the store
with everything its last flush wrote, whether or not it collects, and clears
what was left in the working directory `<store>.collecting/`. A failure is
logged at ERROR and the same start carries on with the store as it was. That
includes a rename that Windows refuses because the old file is still mapped,
which the next start tries again. `temp`/`memory` stores and a store with no
root yet are skipped, as is a file an [online
collection](#store-garbage-collection-online) made that has still to take the
store's name.

The flag pairs with `venue:restart` — restart with it set and the successor
process collects on its way up. Collecting a **running** venue without a
restart is `v/ops/venue/gc` — see [Store garbage collection
(online)](#store-garbage-collection-online). The `gc` block sits alongside
the creation policy fields below and is not passed through to Convex.

### Etch store policy (`etch`)

An optional `etch` block (Convex 0.8.11+) sets the Etch creation policy for
the venue's store — including **encrypted Etch v3**:

```json
{
  "store": "/data/venue.etch",
  "etch": {
    "version": 3,
    "cipher": "aes-256-ctr",
    "encryptIndex": true,
    "key": { "env": "COVIA_ETCH_KEY" }
  }
}
```

- `version` / `mapping` / `buildChains` / `publicKeyHint` / `cipher`
  (`none`, `aes-256-ctr`, `chacha20`) / `encryptIndex` pass through to
  Convex's `EtchConfig` unchanged. A v3 store keeps only what its last flush
  wrote, and one that crashes with writes since that flush needs repair before
  it opens ([PERSISTENCE.md](PERSISTENCE.md)).
- `key` is Covia-side: the 32-byte store encryption key as hex, sourced from
  `{"env": "VAR"}`, `{"file": "path"}` (operator-secured file, such as a
  mounted Kubernetes Secret), or an inline hex string (dev/test only — never
  commit key material). A value read from a variable or file is trimmed.
- **Key identity** (consistent with venue key management): the master key is
  treated as an Ed25519 seed and identified by its derived public key — the
  same identifier scheme as venue identity keys and keystore aliases. New
  files stamp that identity as the Etch v3 `publicKeyHint` automatically
  (set `publicKeyHint` explicitly to pin your own label), and opening
  verifies the file's hint against the configured key, so a wrong key fails
  with a precise identification error, never a decrypt failure.
- The store key is **independent of the venue identity `seed`** — rotate and
  guard them separately. For an encrypted store, configure the identity via
  `seed` (from a file or variable kept off the store's disk) or `keystore`
  rather than relying on the auto-generated plaintext `venue.key` beside the
  store (the venue warns about that combination: encrypted data with the
  identity readable off the same disk).
- For an encrypted **vault**, keep content in the store: with
  `storage.content: file`, asset content bytes are written outside the
  encrypted store as plaintext files (the venue warns). The lattice default
  keeps everything — workspace, DLFS drives, secrets, content — inside the
  encrypted Etch file.

**Embedders** hold vault key material in their own code (KMS, passphrase
derivation, HSM) rather than config: compile the policy with a key
*function* and adopt a caller-opened store —

```java
EtchConfig policy = config.getEtchConfig(hint -> myKms.vaultKey());
VenueServer server = VenueServer.launch(venueConfig,
    EtchStore.create(vaultFile, policy));
```

No key material touches config, environment, or disk on this path; hint
management is the embedder's concern. The key function and the config `key`
field are mutually exclusive. A keyless encrypted policy constructs (so
embedder configs validate) but fails closed on an operator launch.
- The policy applies to file stores and `"temp"` stores; `"memory"` is not an
  Etch store and rejects an `etch` block.
- Fail-closed: an invalid field, unresolvable key, wrong-sized key, an
  encrypted cipher without a key source, or the wrong key for an existing
  encrypted file are all startup errors, never an empty store. The store
  encryption key is independent of the venue identity `seed`; rotate and guard
  them separately.
- **An existing store keeps its encryption.** These settings take effect when
  the store file is created. A venue with an unencrypted store still starts when
  `cipher` is added later, and the store stays unencrypted: the venue logs a
  warning at each start, and `stateEncrypted` in `v/ops/venue/show-config` is
  false, since it is read from the store and not from these settings. Garbage
  collection doesn't encrypt a store either (rebuilding one with encryption is
  covia#1041).

## Venue identity

Identity resolution order: `seed` → `keystore` → `venue.key` next to a
persistent store → freshly generated. A venue on an ephemeral store
(`temp`/`memory`) without `seed`/`keystore` gets a **new DID every start —
by design** (#208): a stable identity is something the operator pins
explicitly, not something the venue persists behind their back.

`seed` takes the identity from wherever the operator keeps it: inline hex,
an environment variable (`{"env": "COVIA_SEED"}`) or a file (`{"file":
"/secrets/seed"}`), each holding 32 bytes of hex. A source that cannot be
read, or does not hold a seed, fails the start. A store belongs to the key
that created it, so moving an existing venue's identity off its volume means
putting the hex from its `venue.key` in the variable or file `seed` names.

For managed keys, point the venue at a PKCS12 keystore in the Convex format
(so keys are created/listed with the Convex CLI — `convex key generate`):

```json
{
  "keystore": {
    "path": "~/.convex/keystore.pfx",
    "alias": "<hex-public-key>",
    "storepass": "...",
    "keypass": "..."
  }
}
```

- `path`: defaults to `~/.convex/keystore.pfx` (env `CONVEX_KEYSTORE` fills absence)
- `alias`: required — the key entry to use (Convex convention: hex public key)
- `storepass` / `keypass`: env `CONVEX_KEYSTORE_PASSWORD` / `CONVEX_KEY_PASSWORD`
  fill absence; missing both config and env is a fatal startup error

Any keystore failure (missing file, bad password, unknown alias) is **fatal** —
the venue never silently falls back to a generated key. Likewise, booting an
existing store with a key that owns none of its venue state fails at startup
naming the store's real owner: venues are keyed by AccountKey, so a wrong key
would otherwise silently create a fresh empty venue and orphan the existing
data. Never commit keystore passwords; use env vars or gitignored dev configs.

### Secret store keys

The per-user secret stores (`s/`) are encrypted with AES-256-GCM under a key
derived from the identity seed, so a venue that keeps its seed reads its
secrets after a restart and no other venue can. Each secret records the key
version that encrypted it (`keyVersion`):

| Version | Key | Use |
|---------|-----|-----|
| 2 | HKDF-SHA256 (RFC 5869) of the seed, no salt, info `covia/secret-store/v2` | every write |
| 1 | SHA-256 of the seed | read only: secrets with no `keyVersion` |

- The info label separates the secrets key from every other use of the seed,
  such as signing as the venue.
- A version 1 secret migrates to version 2 on its next write; reading it does
  not rewrite it.
- `keyVersion` identifies the derivation scheme, not a key generation. Two
  different identity seeds both produce version 2 keys, and the record does
  not currently identify which seed encrypted it. Holding both seeds alone
  is therefore not a complete rotation protocol.
- The secrets key is independent of the Etch store key: on an encrypted store,
  secrets are encrypted twice, under different keys.
- Changing the seed strands every secret. Re-encrypting under a new identity
  key belongs with identity key rotation, which does not exist yet.
- Venue lattice state is also owned by the identity's public key. Keeping a
  `did:web` name unchanged does not migrate that ownership: startup rejects a
  key that does not own the existing venue state. Rotation must coordinate
  signed-state ownership and secret re-encryption (#535, #582).
- A venue older than 0.10.0 cannot read version 2 secrets: rolled back, it
  loses the secrets written since the upgrade until it is upgraded again.
  Configured secrets recover, as startup rewrites them.

An embedder may use `SecretStore` directly, passing
`SecretStore.keys(engine.getKeyPair())` to `store`, `storeIfAbsent` and
`decrypt`, or the `secret` operations (`set`, `list`, `delete`, `extract`).
The deprecated `SecretStore.deriveKey` returns the version 1 key, which reads
version 1 secrets only.

## Time zone (`timezone`)

```json
{ "timezone": "Europe/London" }
```

The zone the venue shows a date in for a reader with no zone of their own:
today, the date its agents are told when their owner has set no `timezone`
of their own (`user:update-config`; [AGENT_CONTEXT.md](AGENT_CONTEXT.md)
§5.11). It is anything Java's `ZoneId` reads: a region such as
`Europe/London`, which keeps its clock changes, or an offset such as `+01:00`
or `UTC`. A value it cannot read fails at start. Omitted, it is the host's
zone, which the JVM reads when it starts: the system's zone on a desktop or
server, and usually `UTC` in a container, which normally sets none. The venue
logs the zone at start and reports it as `timezone` in `/api/v1/status`.

No time the venue keeps depends on it: jobs, sessions, turns and schedules
are instants, in epoch milliseconds.

## Production profile

The defaults suit a venue on a developer's machine. A venue other people reach
should set at least:

```json
{
  "bindAddress": "127.0.0.1",
  "trustedProxies": ["loopback"],
  "corsOrigins": ["https://app.covia.ai"],
  "auth": { "public": { "enabled": false }, "maxTokenLifetime": 2592000 },
  "users": { "autoCreate": false },
  "strictConfig": true
}
```

- `bindAddress` on loopback, with TLS terminated by a reverse proxy in front
  (`deploy/Caddyfile`), or a firewall if the venue must listen on an
  interface itself.
- `trustedProxies` naming that proxy, so rate limiting and the
  authentication throttle see the real client (*Trusted proxies*). A venue
  that receives `X-Forwarded-For` without this set logs one warning.
- `hostname`: the public name the proxy forwards in `Host`. A loopback venue
  checks that name when `allowedHosts` is set (*Host names*).
- `corsOrigins`: `"*"` (the default once `trustedProxies` is set) is right for a public venue — the venue
  never allows credentialed cross-origin requests, so a page on another site
  can only make a visitor's browser do what an anonymous caller could. Set an
  explicit list for a venue whose anonymous reads are not meant for the whole
  internet, or one on a private network (*Browser origins*).
- `auth.public.enabled: false` unless anonymous read access is wanted, and
  `auth.maxTokenLifetime` to bound hand-minted bearers (*Bearer expiry*).
- `users.autoCreate: false` unless any authenticated DID may register itself.
- `strictConfig: true`, so a typo fails startup, or in an adapter's block
  leaves that adapter failed (*Runtime adapter lifecycle*), instead of being
  ignored.
- `Strict-Transport-Security` at the proxy — Caddy needs an explicit
  `header Strict-Transport-Security "max-age=31536000"` — the venue sends the
  other browser hardening headers itself (*Browser security headers*).
- Rate limiting is on by default for a non-loopback bind; leave it on.

At startup the venue logs its posture in one line (`Posture: bind …, public
access …, CORS …, hosts …, security headers …, rate limit …, trusted proxies …`), so a
deployment can be checked from its log.

## Logging

Logging splits along one line: **system-level** events — startup, the
posture line, warnings, errors — are always logged; logging of **normal
operational events** is the operator's choice, per venue, and off by default.

```json
{
  "operations": { "log-format": "json" },
  "venues": [
    { "hostname": "venue.example.com", "logging": { "audit": true, "access": true, "jobs": true } }
  ]
}
```

Per venue (`logging`, all default `false`):

- `audit` — the security audit trail, on the logger `AUDIT`: sign-ins and
  refused credentials (`auth.success`, `auth.failure`, `auth.throttled`),
  logins (`login`), token issue (`token.issued`), user and key administration
  (`user.create`, `user.sudo`, `user.delete`, `user.export`, `user.import`,
  `user.clone`, `auth.key.add`, `auth.key.revoke`), secret
  writes, deletions and extraction attempts (`secret.write`, `secret.delete`,
  `secret.extract`, names and outcomes only), held keys put into, removed
  from or used from a keyring (`keyring.add`, `keyring.remove`,
  `keyring.use`, by holder and public key), and venue administration
  (`venue.gc`, `venue.restart`, `venue.admin`). An event made through a
  callable names it and who called it in `calledThrough`
  ([CALLABLES.md](CALLABLES.md#who-called)). Events carry DIDs, the client
  address, names, outcomes and refusal reasons — never a token, secret value,
  email or content — so they can be kept longer than operational logs.
- `access` — one line per HTTP request on the logger `ACCESS`: method, path
  (never the query string), status, duration, caller DID, client address and
  a truncated user agent. Never headers, credentials or bodies.
- `jobs` — the job lifecycle, on the logger `JOBS`: one line when a recorded
  job is created (`job.created`), one each time it moves to another status
  (`job.status`: `STARTED`, `PAUSED`, `INPUT_REQUIRED`, `AUTH_REQUIRED`, back
  to `STARTED`) and one when it ends (`job.finished`: `COMPLETE`, `FAILED`,
  `CANCELLED`, `REJECTED`). Progress updates log nothing. Fields: `job`,
  `operation`, `name`, `adapter`, `parent` (absent for a top-level job),
  `caller`, `owner`, `status`, `from` (the previous status), and on
  `job.finished` also `durationMs` and `errorCode`. Never input, output or
  error text; the job's record stays the source of truth. An agent's model
  and tool calls are jobs of their own, so an agent venue logs several job
  lines per request; `parent` tells them apart.

Each line is tagged with the venue's hostname, so a process hosting several
venues can be attributed. Every request gets an id either way: it is
returned in `X-Request-Id` and carried by the audit and access lines of that
request, and by the ERROR line for a failure the venue did not expect; a
job line carries the id of the request it happened in, if any. An inbound `X-Request-Id` is kept only from a trusted proxy
(*Trusted proxies*) and only if it is a short plain token.

Per process, in the server document's `operations` block — logging is one
setup for the whole JVM, whichever venues it hosts:

- `log-format`: `"text"` (default) or `"json"`. Text goes to the console and
  a rotating `~/.covia/logs/main.log` (50 MB files, 7 days, 1 GB cap), with
  `AUDIT` and `ACCESS` lines also written to `audit.log` (30 days) and
  `access.log`; `JOBS` lines go to the console and `main.log` only. JSON
  writes one object per line to stdout, with the logger
  name, key-value pairs and request id as fields — the form a log shipper
  routes on, for example to keep `AUDIT` for its own retention period.
- `log-config-file`: a Logback XML file that replaces the shipped profile
  entirely. A missing file is a warning and the shipped profile is used.

## Network binding

```json
{
  "port": 8080,
  "bindAddress": "127.0.0.1"
}
```

- `port`: HTTP listen port (default `8080`; `0` takes any free one). A venue that
  cannot listen on it refuses to start, before it upgrades its store or resumes
  any work.
- `bindAddress` selects one interface. With `127.0.0.1` or `::1`, the
  venue also tries the other loopback family on the same port if available.
- `bindAddresses` selects an exact list of interfaces. For example, to
  serve a local proxy and a private network on the same machine, use the
  machine's own private address alongside loopback.

```json
{
  "strictConfig": true,
  "port": 8080,
  "bindAddresses": ["127.0.0.1", "10.0.0.5"]
}
```

Use one setting at a time. Omitting both binds **all interfaces**. The list
must contain at least one distinct IPv4 or IPv6 literal. Wildcards, names
and duplicate addresses are refused. Include both `127.0.0.1` and `::1` to
require both. Every listed address must bind on the same port, including
when `port` is `0`. If any bind fails, startup fails and releases the others.

All listeners serve the same routes, identity and data. The first address is
used for the venue's own MCP calls. The advertised `hostname` and venue DID
stay the same. A client reaching a named venue over a private address can
supply its expected DID separately with
`VenueHTTP.create(address, expectedDID, auth)`. Use the `id` the venue
publishes in `/.well-known/did.json`. Protect traffic between hosts with
an authenticated, encrypted connection.

Defaults apply to the whole venue. If any address is outside loopback, rate
limiting defaults on, Private Network Access defaults off, and CORS and Host
checks use the LAN defaults below. Set `corsOrigins` and `allowedHosts`
explicitly to restrict them. Set `strictConfig: true` when a configuration
may also reach older versions that would ignore `bindAddresses` and listen
on every interface.

## Trusted proxies (`trustedProxies`)

```json
{
  "trustedProxies": ["loopback"]
}
```

Everything keyed on the caller's address — the request rate limiter for
anonymous callers, and the authentication throttle — needs to know who the
caller is when a reverse proxy sits in front of the venue. Without this
setting the connection's own address is the client and `X-Forwarded-For` is
ignored, so behind Caddy every caller would share one bucket. List the
proxies the venue accepts a forwarded address from: IP literals
(`203.0.113.5`), CIDR ranges (`10.0.0.0/8`, `fd00::/8`) or `"loopback"`.
Hostnames are refused, so trust never depends on DNS.

The client is then the rightmost `X-Forwarded-For` hop that is not itself a
trusted proxy — the one the proxy appended, which the client cannot forge.
Caddy on the same host: `["loopback"]`. A container published on loopback
behind a host proxy sees the bridge network instead, e.g. `["172.16.0.0/12"]`.

## Browser origins (CORS)

`corsOrigins` controls which browser origins may read venue responses. The
legacy string form remains supported, while an array can name every legitimate
frontend explicitly:

```json
{
  "corsOrigins": [
    "https://app.example.com",
    "https://admin.example.com",
    "loopback"
  ],
  "allowPrivateNetwork": false
}
```

Supported forms:

- Omitted — for a **local venue** (only loopback listeners and no
  `trustedProxies`), `["loopback", "https://app.covia.ai",
  "https://preview.covia.ai"]` and the origin of its `baseUrl`, which its own
  pages have; otherwise `"*"`. Any web page the person
  visits can make their browser call a venue on their own machine, so by
  default only pages served from that machine or by the venue itself, and
  Covia's own apps, may read its responses (security#60). Any other hosted page that should reach a local
  venue must be listed, and a list given replaces the default, e.g.
  `["loopback", "https://app.covia.ai", "https://tools.example"]`.
- `"*"` — allow every valid HTTP(S) origin. The default for a LAN or public
  venue, but permissive for venues holding private data.
- One origin string — allow exactly that browser origin.
- An array of origin strings — allow any listed origin.
- `"loopback"` — allow literal `localhost`, `127.0.0.1`, or `::1` on any
  port, over HTTP or HTTPS. Matching never resolves DNS, so names such as
  `localhost.example` do not qualify.
- `false`, `"none"`, or `[]` — disable CORS entirely: requests still work,
  but no `Access-Control-Allow-Origin` header is emitted.

Specific-origin and loopback responses echo the accepted request origin and
emit `Vary: Origin`; a denied browser origin receives HTTP 403 without an
allow-origin header. Entries should be origins only (`scheme://host[:port]`),
not URLs with paths. For compatibility with the previous Javalin setting, a
bare configured host defaults to HTTPS. Invalid or ambiguous configuration
fails at startup rather than silently widening access.

A page from an allowed origin may send `Authorization`, `X-Covia-Ucans`,
`Last-Event-ID` and the headers of an MCP or A2A client (`Mcp-Session-Id`,
`MCP-Protocol-Version`, `Mcp-Method`, `Mcp-Name`, `A2A-Version`,
`A2A-Extensions`), and may read `Mcp-Session-Id`, `WWW-Authenticate`,
`Retry-After`, `Location`, `ETag` and `X-Request-Id`.

`allowPrivateNetwork` emits the browser Private Network Access response header
(`Access-Control-Allow-Private-Network: true`) after the origin passes the CORS
policy, so a hosted https page can reach this venue on a loopback/private
address (Chrome/Edge/Firefox otherwise fail such a fetch with `TypeError`).

Its **default follows the bind**: a venue with only loopback listeners
answers PNA preflights automatically — that is
the "hosted demo → the venue you just started locally" first-touch flow, and a
loopback venue is reachable only from its own machine. A public- or LAN-bound
venue (including the default all-interfaces bind) keeps it **off**: PNA exists
to stop public origins reaching private-network services, and a public-internet
venue never receives a PNA preflight anyway. Set `allowPrivateNetwork` explicitly
to override in either direction — `true` to answer preflights on a non-loopback
dev venue (accepting that a public origin may then reach it across the private
network), or `false` to refuse them even on loopback. The checked-in
`local-dev.json` binds loopback, so the demo flow works without setting it.

A preflight from an origin the CORS policy refuses gets no PNA header either,
so on a local venue with the default CORS policy only loopback pages get it.

> **Safari caveat:** Safari has no PNA opt-in and blocks localhost-from-https
> regardless of this header. The universal answer for a hosted page reaching a
> local venue is an https venue (or a tunnel); the header unblocks the
> Chrome/Edge/Firefox majority only.

## Host names (`allowedHosts`)

CORS stops another site reading responses, but a DNS-rebinding page
(`attacker.example` re-pointed at `127.0.0.1`) makes same-origin requests that
CORS never sees. They still carry the attacker's name in `Host`, so the venue
refuses a request naming a host it does not answer to with **421 Misdirected
Request**, before any route or CORS header (security#60). The same holds for
opening a WebSocket.

```json
{
  "allowedHosts": ["venue.lan", "venue-alias.example.com"]
}
```

- Omitted — checked for a local venue (only loopback listeners, no
  `trustedProxies`), not checked otherwise, since a LAN or public venue's
  names cannot be known in advance.
- An array of host names (no scheme, port optional and ignored) — checked on
  any bind. `[]` turns the check on with no extra names.
- `"*"` — never checked.

When checked, the venue always accepts an IP literal (rebinding needs a
name), `localhost` and `*.localhost` (browsers resolve these to loopback
themselves), its `hostname`, and the host of `baseUrl`, plus the listed
names. From a trusted proxy (`trustedProxies`) `X-Forwarded-Host` must pass
too. A refused request is logged with the name it carried, so a missing
entry shows up in the log.

A venue that binds loopback and is reached through a tunnel is a local venue
unless it sets `trustedProxies`. Set its `baseUrl` to the tunnel's address, and
both the tunnel's name and the venue's own pages there are accepted.

## Browser security headers (`securityHeaders`)

```json
{
  "securityHeaders": true
}
```

On by default. The venue's own sign-in page (`/login`) carries
`X-Frame-Options: DENY`, `Content-Security-Policy: frame-ancestors 'none'` and
`Referrer-Policy: no-referrer`, so no other site can frame it; the content and
asset endpoints carry `X-Content-Type-Options: nosniff`, so a browser never
runs stored bytes as the venue's origin. Each is a default: a handler that has
set the header keeps its value. Nothing is applied to other responses, and an
embedder's own routes are never touched; an embedder that wants these defaults
on a page of its own calls `SecurityHeaders.page` or `SecurityHeaders.content`,
and one that wants `nosniff` and `no-referrer` on every response of its own
calls `SecurityHeaders.response` from an after-handler it registers.
Set `false` to turn them off. `Strict-Transport-Security` is deliberately not
among them: add it at the TLS terminator (`deploy/Caddyfile` or equivalent),
which knows the origin is https.

`corsOrigins` also decides which pages may open a WebSocket on the venue, on any
route: browsers do not stop a page opening one to another site, so the venue
refuses an `Origin` that the setting does not allow with 403. The venue's own
pages are allowed by the origin of its configured `baseUrl`. A client that sends
no `Origin`, which is any client but a browser, is unaffected.

The startup posture line shows the effective `corsOrigins`; `"*"` is the right
value for a public venue (see *Production profile*).

## System tray

When `MainVenue` runs on a desktop (not headless), each venue gets a system
tray icon: hover shows the venue name, port and DID; the menu offers **Open
Venue** (status page in the browser — double-click does the same), **Close
Venue** (that venue; the process exits when the last one closes) and **Exit**
(all venues). Close/Exit run the full shutdown flush, same as SIGTERM.

Headless JVMs (Docker, CI, servers) and unsupported desktops run without an
icon. A Java exception from the tray never takes a venue down, but a crash in
the JDK's native AWT code ends the whole process. This has happened on
Windows when the PC woke from Modern Standby: AWT re-reads the display
devices on wake and its native code failed with an access violation. No JDK
fix is known.

So run long-running or unattended venues without a tray. A Socket Mode bot
on a laptop is one. Set `"tray": false` on a venue, or `COVIA_NO_TRAY=1` in the
environment. Either is checked before any AWT class loads. `"tray": false` on
any venue in a process keeps the tray out of the whole process, since every
venue in it shares the crash. See `covia.venue.Tray`.

## Process restart and executable upgrade

A standalone `java -jar covia.jar` venue publishes
`v/ops/venue/restart`. It gracefully closes every venue hosted by that JVM and
starts a replacement executable Covia jar. Omit `jar` to restart the current
version:

```json
{
  "jar": "releases/covia-0.9.6.jar",
  "sha256": "<optional 64-character hex digest>",
  "startupTimeout": 60000
}
```

The operation validates the successor before accepting the request and commits
its Job result before shutdown begins. A helper from the current jar then:

1. waits for the old JVM and all its shutdown hooks to exit;
2. starts the successor with the same JVM arguments, application arguments,
   working directory and environment;
3. waits until every configured venue has launched; and
4. starts the current jar instead if the successor exits or misses the startup
   deadline.

Use immutable, versioned jar paths and keep the current jar in place until the
handoff finishes; it is the rollback artifact. A successor from before this
facility cannot emit the readiness signal and therefore triggers fallback.
Embedded `VenueServer` instances have no process owner and reject this
operation. Inside a container this restarts a jar already available in that
container; it does not replace the container image.

This is process-wide authority, distinct from adapter management: venue
authority ([VENUE_AUTHORITY.md](./VENUE_AUTHORITY.md#how-it-works-today)) for
`admin/venue/restart` on `<venue DID>/process`, plus `invoke` on its reference when
called through a generic invocation surface. There is no configuration bypass
or enable flag.

## Shutdown (`shutdown.graceMs`)

```json
{ "shutdown": { "graceMs": 2000 } }
```

How long `Engine.close()` lets in-flight jobs finish before their adapters
are asked to suspend them. An upper bound: shutdown proceeds as soon as
nothing is in flight. Default 2000; `0` suspends at once. What "suspend"
means is the adapter's decision — bounded in-process work is cancelled
("Venue shut down"), a job whose adapter can suspend it is paused,
and a durable wait is recorded and restored at the next boot. See
[JOBS.md § Shutdown](JOBS.md#shutdown).

## Store garbage collection (online)

`v/ops/venue/gc` collects the Etch store **while the venue keeps serving**
(covia#452). It drives Convex's online cycle: from the start of the cycle
writes go to a fresh target file and reads fall back to the old one; the
root-reachable tree is swept across alongside live writes, verified, and the
venue cuts over. The venue then keeps using its original store handle as a
view over both files, so nothing in memory has to be rebound; the successor
is retained only to be cleanly closed at shutdown, when the superseded file
is deleted (or on the following start where the platform still pins it) and
the collected file is adopted under the store's name.

```json
{}                      // collect; the Job stays STARTED for the sweep
{"status": true}       // {file, bytes, inProgress, sweepComplete, completed, collectedFile?, collectedBytes?}
{"cancel": true}       // roll a running cycle back; nothing written during it is lost
{"restart": true}      // restart after cutover so the disk comes back now
{"backupFile": "/var/backups/covia/checkpoint.etch"} // retain the pre-cycle store
```

The result carries `bytesBefore`, `bytesAfter`, `reclaimed`, `elapsedMillis`,
`collectedFile` and `reclaimedAt` (`shutdown`, `restart`, or `backupRemoval`). Cancelling the
Job cancels the cycle. Constraints:

- **One collection per process.** The successor cannot be threaded into the
  running node, so a second `gc` is refused until the venue restarts — which
  adopts the collected file and, with `etch.gc.onStart`, collects again on the
  way up. `restart: true` chains the two.
- Needs free disk of about the current file size; about 2× disk is used until
  the superseded file is deleted, and reads cost a little more during the
  cycle. `temp`/`memory` stores are refused.
- **Not on an encrypted store without a backup.** If the venue crashes during
  the cycle, an encrypted (Etch v3) store can't be reopened. Take a stopped
  backup first, or collect at startup instead (`etch.gc.onStart`), which this
  does not affect.
- **Venue-owned**: venue authority for `admin/venue/gc` on `<venueDID>/store`,
  checked like `admin/venue/restart`. `restart: true`
  additionally requires `admin/venue/restart` on `<venueDID>/process` and a
  `MainVenue`-managed process, both checked before any collection starts.

### Retaining a store checkpoint

Set `etch.gc.retainSuperseded: true` to retain the superseded store during both
startup GC (`etch.gc.onStart`) and online `venue:gc`. It defaults to false.
Each retained file gets a unique `<store>.checkpoint-<time>-<uuid>.etch` name
beside the store, outside Convex's automatic recovery naming scheme. Startup
GC logs the checkpoint path after closing the old store; online GC returns it.
Normal reopening neither adopts nor prunes these checkpoints. Operators own
retention and removal, and retained files continue consuming disk space.

The operation's optional `retainSuperseded` boolean overrides that policy for
one cycle. `backupFile` selects an explicit destination and implies retention;
combining it with `retainSuperseded: false` is rejected. Neither retention option
can accompany `status` or `cancel`.

This retained-file mechanism is separate from the independent online root export
requested in [Convex #750](https://github.com/Convex-Dev/convex/issues/750).
An explicit export will have its own API when upstream supports it.

`backupFile` uses Convex's `completeGC(backupFile)` API to retain a hard link to
the original store. Covia flushes its hosted root before starting the cycle;
the checkpoint contains the persisted state at that boundary. Workspace and
DLFS writes made during or after collection go into the live successor, leaving
the checkpoint at its earlier state. This is a store checkpoint, not a copy of
external content files, venue configuration, jars or encryption keys.

The destination must be a new filename on the same filesystem, with an existing
parent directory and hard-link support (the same NTFS volume on Windows).
Existing paths and Etch recovery filenames are refused. `backupFile` cannot be
combined with `status` or `cancel`.

The result reports the canonical `backupFile` and `backupReadyAt: "shutdown"`
(or `"restart"` with `restart:true`). **Job completion does not mean the backup
is ready to open or copy.** The venue retains the old store handle, and Convex
requires that handle to close cleanly first. After successful shutdown/restart,
treat the checkpoint as read-only and copy it to a separate file before restoring
a venue with the corresponding configuration and encryption keys. Copy it to
separate storage for an independent backup. An interrupted cycle or unclean
shutdown does not confirm a usable checkpoint.

Retaining the checkpoint retains the original file's disk allocation, including
its garbage. `reclaimed` reports potential savings; `reclaimedAt: "backupRemoval"`
means both the old handle must close and the retained checkpoint must be removed
before that space can be recovered. The one-cycle-per-process restriction still
applies, so this API does not yet provide repeated, immediately exportable online
checkpoints.

`VenueGcOperationTest` exercises the real venue operation while the Convex GC
cycle is held open: concurrent workspace/DLFS reads and writes, plain/encrypted
checkpoint restoration, live-store restart, cancellation, and a competing backup
file creation that must fail without losing writes or replacing the file.

## Embedded startup readiness

`VenueServer.launch(...)` waits until the venue is ready. `launchAsync(...)`
returns a `CompletableFuture<VenueServer>` that completes after the HTTP
listener starts. Both support an engine-aware pre-start hook:

```java
CompletableFuture<VenueServer> ready = VenueServer.launchAsync(
    config, routeContributors, engine -> {
        backend.bind(engine);
        engine.registerAdapter(new ProductAdapter(backend));
        return backend.prepareAsync()
            .thenRun(() -> engine.registerAdapter(new SearchAdapter(backend)));
    });

VenueServer server = ready.join();
```

The hook receives a restored, prepared Engine with built-in and configured
module adapters installed and their current catalogue published. Configured secrets
and available configured MCP tools are provisioned before the hook. Adapters
registered or replaced in the hook are published immediately. Its returned stage
must finish before Jobs and queued agents are recovered. Scheduled events and
adapter-owned inbound workers stay idle during assembly: a venue takes part in
the application's updates only once it has started. An already-completed stage
(`CompletableFuture.completedFuture(null)`) is sufficient for synchronous setup.

Actions that must precede live work belong in the hook's returned chain.
Continuations attached to `ready` run after the venue is live. Overloads
accepting a caller-opened `AStore` have the same hook and transfer store
ownership to the venue. Startup failure closes acquired resources before
exceptional completion. Cancelling the readiness future releases a pending
hook wait and initiates cleanup after the current synchronous startup step;
the embedder remains responsible for its own hook's
asynchronous work.

Applications that already own a lattice host use the same startup sequence
without HTTP through `Engine.launch(...)` or `Engine.launchAsync(...)`:

```java
// The host must restore its root before the application is built on it,
// which then mounts the venue with its key pair.
CoviaApplication application = host.addApplication(new CoviaApplication(host));
Engine engine = application.mount(keyPair, config);
CompletableFuture<Engine> ready = engine.launchAsync(prepared -> {
    backend.bind(prepared);
    prepared.registerAdapter(new ProductAdapter(backend));
    return backend.prepareAsync();
});
ready.join();
```

Call launch once on a new or prepared engine; do not call `start()` first.
It installs the built-ins and configured modules, publishes the catalogue,
provisions configured secrets, seeds MCP, awaits the hook, recovers Jobs and
queued agent work, then activates workers and takes part in the application's
updates (EMBEDDING.md, Time). An adapter that fails to start does not fail the
launch: the venue runs without it ([Runtime adapter lifecycle](#runtime-adapter-lifecycle)).
Do not copy this sequence into the application. `prepare()` and `start()`
remain low-level APIs for manually assembled runtimes and tests: they do not
provide a complete venue bootstrap.

The hook may invoke installed operations, for example `covia:write` to seed skills
and `agent:create` / `agent:update` to apply configuration before queued work runs.
Explicitly invoked Jobs execute immediately; include their completion in the
returned stage when setup depends on their results. The hook must return a non-null
stage covering all prerequisite setup. It must not start autonomous workers,
perform recovery or wait for operations requiring running workers or schedules.
Recovery skips already-live Jobs started by the hook. Recovered work can execute
after the hook completes, before launch returns. The hook may override configured secrets; startup does not provision
them again afterwards. Configured MCP discovery retains its best-effort policy:
the hook is not a guarantee that every remote server was reachable.
Adapters must start autonomous workers in `AAdapter.start()`, not
their constructor, configuration or installation hooks.

Unlike VenueServer, Engine never takes ownership of the caller's application,
host or store. Close Engine before the host and store, including during failure
cleanup. Startup failure closes engine-owned resources but does not roll back
durable writes or application effects; retry with a new engine. Cancellation
requests cleanup without interrupting store I/O, does not cancel the supplied
hook stage, and the cancelled future does not indicate cleanup has finished.
The application must stop its own setup tasks and prevent late access to the
closed engine.

## Embedded route policy

`VenueServer.launch(config, routeContributors)` lets a Java application mount
its own Javalin routes on the venue server. Covia 0.8 makes ownership explicit:
**a contributed route is raw Javalin by default, regardless of its path**.
Putting an application route under `/api/*` does not implicitly add Covia
authentication, admission, rate limiting, or lattice persistence.

This is a deliberate security boundary. An embedder controls its complete HTTP
surface and opts into only the venue services that route needs:

| `VenueRouteFeature` | Effect |
|---|---|
| `AUTHENTICATED_IDENTITY` | Require a venue-accepted bearer credential; expose both the authenticated credential identity and its mapped venue user; do not create/admit a venue user |
| `ADMITTED_USER` | Require a venue-accepted credential and admit its mapped venue user; unknown users follow `users.autoCreate` |
| `RATE_LIMITED` | Apply the configured per-venue-user HTTP token bucket (or per-IP when the route has no identity) |
| `LATTICE_SYNC` | Sync venue lattice state after the matched handler completes |

The features are independent and can coexist with application-owned
`RouteRole` values. Covia ignores roles it does not recognise:

```java
import static covia.venue.server.VenueRouteFeature.*;

VenueServer server = VenueServer.launch(config, List.of(routes -> {
    // Deliberately public; no Covia policy is inferred from the path.
    routes.get("/healthz", ctx -> ctx.result("ok"));

    // Authenticated product identity, without venue-user admission.
    routes.get("/api/product/me", product::me,
        AUTHENTICATED_IDENTITY, RATE_LIMITED);

    // Authenticated product mutation that writes lattice-backed state.
    routes.post("/api/product/consent", product::recordConsent,
        AUTHENTICATED_IDENTITY, RATE_LIMITED, LATTICE_SYNC);

    // A native venue user performing an admitted operation.
    routes.post("/api/operator/action", operator::act,
        ADMITTED_USER, RATE_LIMITED, LATTICE_SYNC);
}));
```

After Covia-managed authentication, extension handlers can read both sides of
the mapping:

```java
AString credentialIdentity = AuthMiddleware.getAuthenticatedIdentity(ctx);
AString venueUser = AuthMiddleware.getVenueUserDID(ctx);
```

They are equal for a self-sovereign `did:key` user. For a registered named-user
key they differ: the authenticated identity is the key DID, while the venue
user is the stable named DID used for admission, capabilities, job ownership,
MCP allowlists, and rate limiting. `getCallerDID(ctx)` remains a compatibility
alias for the venue user.

An extender may instead own authentication end-to-end. Its own Javalin `before`
handler verifies the credential and mapping, then publishes the result with
`AuthMiddleware.setRequestIdentity(ctx, authenticatedIdentity, venueUserDID)`.
That method only attributes the request: it does not verify credentials, admit
a user, or persist anything.

These features apply to WebSocket routes too, except `LATTICE_SYNC`; see
[EMBEDDING.md](EMBEDDING.md#websocket-routes).

Native Covia REST, MCP, and A2A routes carry internal policy roles and retain
their normal admission, rate-limit, and sync behavior. Application routes do
not need—and generally should not use—the internal `COVIA_*` roles.

Framework-level exception mapping is also policy-neutral. Standard Javalin
HTTP exceptions retain Javalin's response formats, structured details, and
protocol headers (such as `Allow` on a 405). Unexpected exceptions are logged
with their stack trace server-side and returned through the same mapper with a
bounded class-and-message diagnostic. Covia safely renders the selected HTML
representation because Javalin's default mapper does not escape it. An extender
can register a more-specific Javalin exception mapper in its route registrar;
that mapper takes precedence over Covia's generic fallback.

### Python operations

The optional Python adapter exposes only operator-configured scripts. There is
no caller-supplied `eval` operation: allowing arbitrary operation metadata to
select source or a host path would turn ordinary venue invocation into host
code execution. Its design, and the redesign proposed for it, are in
[adapters/PYTHON.md](adapters/PYTHON.md).

```json
{
  "modules": [{
    "path": "modules/covia-python-adapter-<version>-module.jar",
    "sha256": "<optional 64-hex module digest>"
  }],
  "adapters": {
    "python": {
      "library": "/usr/lib/libpython3.13.so",
      "operations": {
        "health/score": {
          "script": "/opt/getmine/python/health_score.py",
          "function": "main",
          "name": "Calculate health score",
          "description": "Calculates a score from a health record",
          "input": { "type": "object" },
          "output": { "type": "object" }
        }
      }
    }
  }
}
```

This installs `v/ops/python/health/score`. Each function receives one Python
value converted from the Covia input and its return value is converted back to
a Convex value. A function whose settings add `"principals": true` receives a
second value, a dict of the principals of the frame it runs in
([AUTHORITY.md](AUTHORITY.md#the-fields)): `authority`, the principal whose
authority it runs with, and `caller`, the authority that called into that
frame, left out at the top level. Run through a callable, `authority` is the
callable's issuer and `caller` whoever called it, so a script can keep state
for each caller apart, keyed by the caller:

```python
visits = {}

def main(value, principals):
    caller = principals.get("caller")
    visits[caller] = visits.get(caller, 0) + 1
    return {"visits": visits[caller]}
```

Script globals persist for the venue lifetime and are released on shutdown. Script paths may be absolute or relative to the venue process.
Scripts are loaded, running their top-level code, once, when the adapter first
starts; a disabled adapter runs none. A script that is not a readable file is
refused with the rest of the settings, and one CPython cannot load fails the
adapter's start; either way the adapter is left failed, its operations
refused, until a restart loads them. The operations are published from these
settings as the adapter installs, so `adapter/configure` refuses any change to
them while it is installed: change them here and restart the venue.

Running Python is the operator's, since the code runs in the venue process
with the venue's power. Each configured function needs `admin/execute/python`
on the venue resource that names it, `<venueDID>/python/operations/<id>`. The
venue and its unrestricted agents hold it. The operator lets a user run one
function or all of the venue's Python (`<venueDID>/python`) with a UCAN the
venue issues to that user, which the user presents with its requests
([ADMIN.md](ADMIN.md#current-venue-level-admin-functions)). To offer a
function to others without a grant, the venue publishes it as a callable,
which decides who may call it and with what caps
([CALLABLES.md](CALLABLES.md)).

Callers never provide source, script paths or global names: the operator
configures each function. A config that still names `instances`, which earlier
releases used for per-user copies of a template, is refused with a message
saying what replaces it: configure each function under `operations`, and offer
it to others through a callable.

Python is a separate loadable module and is not present in `covia.jar` or the
standard Docker image. Listing the module enables it;
`adapters.python.enabled: false` switches it off. When the stable FFM API
(Java 22+), native access, or a compatible CPython 3.10–3.14 shared library is
unavailable, it fails to start and is left failed with the reason. Venue
startup continues, and native tests skip when
these prerequisites are absent. Use `--enable-native-access=ALL-UNNAMED` in
production. `library` is optional when normal discovery succeeds; set it
explicitly for reproducible deployments.

Python runs in the venue process and is not a sandbox. Configured scripts and
native extensions have the venue process's filesystem, network, and memory
authority; only the operator should control them. Use process or container
isolation when code is not fully trusted.

### Upgrading an embedded venue from 0.7 or earlier

This route policy is a breaking security change for embedders that relied on
an `/api/*` prefix to inherit venue middleware. Before changing the dependency:

1. Inventory every contributed route; classify it as deliberately public,
   Covia-authenticated, or authenticated entirely by the application.
2. Add `AUTHENTICATED_IDENTITY` or `ADMITTED_USER` to every route using Covia
   credentials. Do not use URL placement as policy.
3. Add `RATE_LIMITED` where the venue limiter is part of the route's abuse or
   cost protection. Enabling `rateLimit` in config alone does not select a raw
   contributed route.
4. Add `LATTICE_SYNC` to handlers that directly mutate lattice-backed state.
5. Test missing, invalid, expired, and wrong-audience credentials; verify public
   routes remain public and authenticated product identities are not silently
   provisioned as venue users.
6. Re-test native REST and MCP admission separately from product authorization.

Treat a dependency-only upgrade with no route audit as unsafe: it can turn a
previously protected contributed route into a raw route without changing its
URL or handler.

## Rate limiting

```json
{
  "rateLimit": {
    "enabled": true,
    "rps": 100,
    "burst": 300
  }
}
```

**Request rate** (`rps`, `burst`) — a token bucket per caller identity (all
anonymous callers share the venue `:public` DID → one bucket) on native Covia
REST/MCP/A2A routes and contributed routes carrying `RATE_LIMITED`. A denied
request short-circuits with **429 + `Retry-After`** before any handler runs.
Deliberately coarse/high — it's a flood backstop, not a normal-traffic gate.
The venue sets no limit on how many jobs a caller has
([JOB_EXECUTION.md](JOB_EXECUTION.md)).

`enabled` defaults **on** for a LAN/public bind and **off** for a loopback bind
(the embedded-venue case, where the only caller is a trusted local process); an
explicit `enabled` always wins.

**Authentication throttle** (`authFailuresPerMinute`, `authFailureBurst`,
`authConcurrency`) — under the same `enabled`, backpressure on credential
checks themselves, keyed on the client address (see *Trusted proxies*), since
a rejected credential has no DID to key on and has already cost a signature
check or, for a `did:web` subject, an outbound fetch (#539).

- The **failure budget** counts *rejected* credentials, never attempts: an
  address may fail `authFailureBurst` times (default 40), refilling at
  `authFailuresPerMinute` (default 20). Over budget, every credential from
  that address is answered **429 + `Retry-After`** before any verification —
  a valid one too — until the budget refills. Requests presenting no
  credential are never charged. One WARN is logged per address when it
  crosses the line.
- **In-flight limit** (`authConcurrency`, default 1): further concurrent
  authentications from one address wait up to `blockMs` (default 3000) for
  the one in flight, then shed with 429, so an address cannot fan out
  outbound DID resolution in parallel. Keep `blockMs` under typical client
  read timeouts so a waiting caller gets a clean 429, not a socket timeout.
  Failed `did:web` resolutions are also remembered for a minute, so a stream
  of bad tokens for one DID costs one fetch. The document's host is the
  token's choice, so it passes the outbound guard (see `http.allowedHosts`):
  a `did:web` whose name resolves to a private address is never fetched
  unless its host is allowed, and with the `http` adapter disabled no remote
  `did:web` identity resolves. A document must arrive whole within 5 seconds
  and be at most 64 KiB, its first 32 signing keys count, and a `did:web` has
  at most 2,048 characters. No document is fetched for a token that has
  expired, is not valid yet or names another audience.

```json
{
  "rateLimit": { "authFailuresPerMinute": 20, "authFailureBurst": 40, "authConcurrency": 1, "blockMs": 3000 }
}
```

## Authentication method implementations (`auth.methods`)

An explicit `auth.methods` object selects trusted authentication implementations
from installed adapters. For example, to accept existing key and UCAN bearers:

```json
{
  "auth": {
    "methods": {
      "key": { "adapter": "auth", "implementation": "keyJwt" },
      "ucan": { "adapter": "auth", "implementation": "ucanBearer" }
    }
  }
}
```

The built-in `auth` adapter also contributes `providerToken` for the `oidc`
method. Its existing provider configuration remains under `auth.oauth` during
this compatibility phase. Custom adapters own their protocol settings under
`adapters.<name>` and implement `AuthenticationMethods`; a public operation
asset cannot register a verifier. Omit `implementation` only for an adapter
contributing exactly one implementation. References never load or enable code.

The explicit object is the whole selection: `{}` selects no methods. Omitting
`auth.methods` preserves existing defaults, including legacy venue JWTs.
**Any explicit selection rejects those legacy JWTs**, whose originating login
method is unknown; existing browser-login JWTs cannot satisfy a method allowlist.
This setting does not change public/anonymous access, admission or capabilities.

Invalid shapes, unknown adapters/selectors and ambiguous references fail startup.
Host-installed adapters may be supplied in the pre-start hook. Disabling or
removing an adapter immediately withdraws its verifiers; enabling it restores
valid references. A verification under way when an adapter changes completes as
it began; later ones use the new configuration. Rejected configuration leaves
the old settings intact.
Bindings themselves are startup configuration, with no separate runtime registry.

`VenueAuthenticator.verify(methodId, input)` accepts transient Convex values
for custom methods. Automatic HTTP bearer classification still selects `key`,
`ucan` or `oidc`; custom transports choose a method explicitly. The extension
does not yet add new ceremonies, assurance policy or revocable sessions.

## Bearer audience and expiry (`auth.requireAud`, `auth.requireExp`, `auth.maxTokenLifetime`)

```json
{
  "auth": { "requireAud": true, "requireExp": true, "maxTokenLifetime": 2592000 }
}
```

`requireAud` (default `true`): a bearer credential must name this venue in
`aud` — its DID, its `did:web` alias, or a value in `auth.acceptedAudiences`. A
credential without `aud` is refused with a reason naming this setting. RFC 7519
leaves `aud` optional, but RFC 8725 §3.9 requires it whenever one issuer's JWTs
go to more than one recipient, as a key holder's do: without it, a token made for
another venue, or for some other purpose, would pass as a login here. Turn it
off only for clients that cannot name the venue. A present `aud` that does not
name this venue is refused either way.

`requireExp` (default `true`): a bearer credential must expire. A self-issued
JWT without `exp`, or a UCAN bearer with `exp: null`, is refused with a reason
naming this setting. The base JWT standard (RFC 7519) leaves `exp` optional
and tells each application to decide; every profile that defines a JWT as a
credential — OAuth access tokens (RFC 9068), OpenID ID tokens, UCAN — requires
it, and so does this venue. Turn it off on a dev venue that wants hand-minted
long-lived tokens. Transport grants (UCAN proofs presented alongside a request)
are delegations, not credentials, and are not affected.

`maxTokenLifetime` (seconds; no cap by default): refuse a bearer that expires
further ahead than this. Deliberately unset by default, since a cap is a
nuisance in development. Worth setting on a production venue — for example
30 days (`2592000`), the frontend's longest identity-token option, or lower.

## Venue identity proof (`auth.venueProof`, `auth.requireVenueProof`)

```json
{
  "auth": {
    "venueProof": [
      { "adapter": "auth", "implementation": "address" },
      { "adapter": "auth", "implementation": "challenge" }
    ]
  }
}
```

An authenticated grid or remote-agent hop (`authenticateAs` `caller` or
`venue`) sends its credential only to a venue proven to hold the DID the
credential is audienced to. `venueProof` lists the mechanisms that may prove
it, in order. The first that proves the DID wins; if none does, the hop is
refused with each mechanism's reason before the credential leaves. The example
is the default.

- `address`: a `did:web` venue at its own address, `https://<host>`, or plain
  http on loopback.
- `challenge`: the venue answers a fresh nonce sent to `POST /api/v1/challenge`
  with a proof signed by its DID's key that names the address dialled. It
  proves a `did:key`. A proof is reused for two minutes for the same target and
  DID; a failure is not. This build verifies challenge proofs but does not
  answer challenges, so other venues prove it only by `address`.

Any listed mechanism is enough, so the list is as strong as its weakest member:
list only mechanisms you trust on their own. An unlisted mechanism is never
tried, and `[]` proves nothing, so every authenticated hop is refused while
anonymous hops are unaffected. Each entry names an adapter and one of its
implementations; an adapter contributes them by implementing
`VenueProofMethods` (ADAPTERS.md). Every entry must be available when the
venue starts, and an entry whose adapter is disabled proves nothing. A
mechanism dials the target through the outbound guard, as the hop does.

A recovered job that authenticated as the venue proves its target again
before authenticating again. If the target is no longer proven, nothing is
sent: the job stays unfinished, and its record says the venue no longer
follows the remote job (`delegation.notFollowed`). The venue never stores a
caller's credential, so a hop with `authenticateAs: "caller"` lasts only as
long as the venue runs: after a restart its job ends, its reason naming the
remote job and its venue, where the caller can follow it. A scheduled hop with
`authenticateAs: "caller"` has no credential and fails; schedule such work at
the target venue instead.

`requireVenueProof` (default `true`): `false` skips proof and takes the DID a
target states at its address, for test venues whose DID cannot be proven where
they are served. It sits outside the list because it proves nothing. See
UCAN.md §5.6.

## Public access (`auth.public`)

```json
{
  "auth": { "public": { "enabled": true, "caps": "unrestricted" } }
}
```

Anonymous callers are attributed to `<venueDID>:public` under the public
capability scope: unset `caps` → the secure read-only default; an explicit
`{with, can}` array → that scope; `"unrestricted"` → no scope (loopback
dev only). Authenticated callers hold the public-user grants ambiently
(covia#254) — the scope governs both. See `docs/UCAN.md` §4.7.

## MCP authentication

MCP discovery is always public. `GET /.well-known/mcp` advertises the
streamable HTTP endpoint and its effective authentication requirement, while
`GET /.well-known/oauth-protected-resource/mcp` publishes RFC 9728-shaped
protected-resource metadata. Neither document exposes the configured DID
allowlist.

```json
{
  "mcp": {
    "auth": {
      "required": true,
      "allowedDids": [
        "did:key:z..."
      ]
    }
  }
}
```

- `required` defaults to the inverse of `auth.public.enabled`. Setting it to
  `false` cannot override a venue-wide `auth.public.enabled: false` policy.
- A non-empty `allowedDids` list implies `required: true`. Bearer
  authentication runs first, including temporal and audience validation, then
  the authenticated caller DID is checked against the list.
- Missing or invalid MCP credentials receive HTTP 401 with a
  `WWW-Authenticate: Bearer` challenge pointing to the protected-resource
  metadata. An authenticated DID outside the allowlist receives HTTP 403.

Covia currently accepts its DID/UCAN bearer profiles rather than acting as an
OAuth 2.1 authorization server. The protected-resource document therefore
uses standard RFC 9728 fields where truthful and carries the Covia bearer
expectation in the namespaced `_meta["ai.covia/authentication"]` extension.

When `auth.oauth.provider` is enabled (CONFIG.md "OAuth authorization server"),
the protected-resource document additionally names that server in the standard
`authorization_servers` member, so a metadata-driven MCP client runs the
authorization-code flow to obtain a bearer instead of needing one pre-issued.
It deliberately does not advertise a fictional `authorization_servers`
entry. A future OAuth bridge can add that standard field without changing the
discovery URLs.

## Access tokens (`adapters.token`)

An access token is a bearer a user or agent creates, acting with its
authority within caps set on it and accepted at the access points it names
([ACCESS_TOKENS.md](ACCESS_TOKENS.md)). An MCP token, made with
`mcp:create-token` and accepted at the venue's MCP endpoint alone, is the
recommended way to connect an external agent. An MCP client sends it as it
would any bearer:

```json
{
  "mcpServers": {
    "covia": {
      "type": "http",
      "url": "https://venue.example.com/mcp",
      "headers": { "Authorization": "Bearer cvtok_..." }
    }
  }
}
```

A token satisfies `mcp.auth.required`, and `mcp.auth.allowedDids` applies to
the token's owner. An unknown, deleted or expired token, or one with no MCP
entry, receives HTTP 401.

```json
{ "adapters": { "token": { "keepRawTokens": true } } }
```

- `keepRawTokens` (default `false`): keep each token's bearer, sealed, beside
  its hash, so `token:get` and `mcp:get-token` can return it again to a caller
  holding `admin/token/<access point>` for each access point it carries. Off,
  the venue keeps only the hash and a lost bearer is replaced by rotating it.
  Turning it off, at start-up or with `venue:adapter/configure`, drops the
  kept bearers at once.

## MCP tool calls: how long they wait

MCP leaves timeouts to the sender: a client waits as long as it chooses and
ends a call with `notifications/cancelled`; a dropped connection is not a
cancellation. So the venue waits for a tool's job as long as the caller does,
within limits that keep waiting from tying the venue up:

```json
{
  "mcp": {
    "toolCallTimeout": 3600000,
    "anonymousToolCallTimeout": 120000,
    "keepAliveInterval": 15000,
    "maxConcurrentToolCalls": 16
  }
}
```

- `toolCallTimeout` (ms, default an hour) is the most an authenticated caller
  waits; `anonymousToolCallTimeout` (default two minutes) the most an
  unauthenticated one does. Past it the call ends as an error result whose
  `structuredContent` is `{status: "running", id, message}`: the job runs on,
  and `grid_job_result` with that `id` collects its result. A read-only call,
  which runs unrecorded, is then given a recorded mirror, and `id` names that
  (`docs/JOBS.md` § Mirrors).
- `maxConcurrentToolCalls` (default 16) is how many calls one caller may have
  in progress; every anonymous caller counts as one. A call over it is refused
  with a message saying so.
- A single `tools/call` from a client that accepts `text/event-stream` and is
  still running after `keepAliveInterval` (ms, default 15 s) is answered as an
  SSE stream. It carries `notifications/progress` at that interval when the
  request's `_meta.progressToken` asks for them — their message the job's
  progress when it reports any (JOBS.md), else "Still working" — which lets the client reset
  its own timeout, and an SSE comment otherwise. A write that fails means the
  caller has gone: the venue stops waiting, frees its place and leaves the job
  running. A quicker call is answered as plain JSON, as before; a call inside a
  batch is answered in the batch and cannot stream.
- `notifications/cancelled` with a call's `requestId`, from the caller that
  made it in the same MCP session, cancels the call and its job.

## User registration (`users`)

Authentication proves control of a DID; it does not create a venue account.
By default, a previously unknown authenticated DID receives HTTP 403 with an
actionable registration message, before a job or user state is persisted.

```json
{
  "users": {
    "autoCreate": false,
    "bootstrap": {
      "alice": {
        "authenticationKeys": ["did:key:z6Mk..."]
      }
    }
  }
}
```

- `autoCreate` defaults to `false`. Keep this setting for private and
  production venues, and provision accounts explicitly with
  `v/ops/user/create`.
- Set `autoCreate` to `true` only when authenticated first-use registration is
  intended, such as a public test venue. The checked-in `local-dev.json` opts
  in explicitly.
- `bootstrap` provisions named venue users and their public `did:key`
  authenticators before HTTP starts. It is first-use only: once a user has any
  authenticator history, later startup never adds, revokes or reactivates keys.
  Private keys never belong in venue configuration or lattice state.

A runtime user ID is always a DID and may use any DID method. `user:create`
accepts a full DID directly (for example a self-sovereign `did:key`) or a
venue-managed `username`. A username requires a public `hostname` and derives
`did:web:<hostname>:u:<username>` — for example
`did:web:venue.example.com:u:alice`, which input and configuration may write
in short form, `u:alice` ([AUTHORITY.md](AUTHORITY.md#where-names-resolve)).
`user:create` and `user:list` are
venue-administrative operations: invoke directly as the venue, or present a
venue-issued UCAN covering `<venueDID>/users` with `admin/user/create` or
`admin/user/read`. Operator code can use `engine.venueContext()` to invoke the
built-in adapter; the [deployment guide](../../deploy/README.md#admit-users-at-runtime)
shows the recorded-job path. An operator-installed adapter may use the same
mechanism. OAuth callbacks are trusted venue provisioners and create the same
did:web-managed account explicitly.

### Storage usage

`user:info` and `user:list`, and their REST forms `GET /api/v1/users/{did}`
and `GET /api/v1/users`, report what each user's data takes up as stored, in
bytes:

- `storage.workspace`: the user's workspace (`w`) and each of their agents'
  workspaces (`n`);
- `storage.drives`: their DLFS drives, including the markers deleted drives
  leave. It is absent when the venue runs without the `dlfs` adapter.

Sizes are Convex storage sizes, so a value held in two places counts twice.
Session and job scratch, jobs, agent records, the inbox, secrets and assets
are not counted. The venue measures storage but sets no limit on it.

### Account deletion

`v/ops/user/delete {"did":"did:..."}` and `DELETE /api/v1/users/{did}`
require venue-issued `admin/user/delete` authority on `<venueDID>/users`. This applies
to the caller's own account too: ordinary users cannot delete themselves.
The venue and shared public principal cannot be deleted. MCP exposes
`user_delete` when the operator includes the `user` adapter in its tool set.

Deletion cancels accepted jobs, stops agents, removes queued schedules, and
atomically removes the user's namespace and login profile/aliases. A small
tombstone records the DID, deletion time and actor; public-key revocations
remain without profile fields or key labels. Repeating deletion while the
account is absent is idempotent. Adapter hooks remove their user-associated state
in the same transaction and then stop their workers; a disabled adapter's do not start again for that account. An unloaded adapter
retains a pending cleanup entry until its implementation is available; the venue
does not guess its schema. An interrupted cleanup can be retried with the same
delete operation; unavailable adapters reconcile before their next activation.
Cleanup failure is reported with access already revoked, and account recreation
remains blocked until all cleanup completes. See
[adapter deletion hooks](ADAPTERS.md#user-deletion-hooks).

The tombstone is **not a permanent registration ban**. Explicit `user:create`,
automatic admission when `users.autoCreate` is enabled, and existing trusted
OAuth provisioning can create an empty account under the same DID. Retained
jobs and cursors from the old account cannot populate the new account. Old
managed authentication keys stay revoked; new keys must be provisioned.
Bootstrap declarations remain first-use only and do not resurrect deleted
accounts on restart. Authentication of a self-sovereign identity remains
distinct from admission: deletion does not revoke that identity's external key.

Logical deletion makes the removed namespace/profile unreachable from current
account state. Physical erasure requires store GC; `v/ops/venue/gc {"status":true}`
reports collection state. Retained checkpoints, backups, replicas and copies
of data in other accounts or externally managed resources have independent
retention. GC of the live store does not erase those copies. See
[store checkpoint retention](#retaining-a-store-checkpoint).

A venue-managed named user may authenticate with any active public key bound
to its authentication-directory record. The self-issued JWT uses the stable
named DID for both `iss` and `sub`, the target venue DID as `aud`, and the
registered multikey in `kid`. Active methods are published in
`/u/<username>/did.json`. `user:authentication-add`,
`user:authentication-revoke`, and `user:authentication-list` manage the
bindings; self-management is allowed, while for another user adding a key
requires `admin/user/authentication-add` and revoking one
`admin/user/authentication-revoke`, on `<venueDID>/users`. Revocation retains an
audit tombstone and takes effect on the next request.

Java clients use the same key without hand-building JWTs:

```java
VenueAuth auth = VenueAuth.namedKeyPair(keyPair, "did:web:venue.example:u:alice");
Venue venue = Grid.connect("https://venue.example", auth);
```

The strategy signs a fresh short-lived token for each request, audienced to the
venue the connection reaches. The connection fixes that DID: the one it was
opened with (`Grid.connect(did, auth)`, or a URL with the DID named), or else
the DID the venue proves at its address — a `did:web` at its own https address,
or any DID on loopback. A venue that presents another DID gets no credential,
and `alsoKnownAs` never re-binds one. `mintToken(venueDID)` is available for
transports that need the raw bearer credential.

Registering a full external DID admits that identity to use the venue; it does
not transfer control of the DID to the venue. A self-sovereign user signs their
own UCAN roots. For username-created
`did:web:<hostname>:u:<username>` users the venue remains the did:web
controller and may issue venue sessions, while registered user-held keys
provide direct self-sovereign authentication as the stable named DID.

## File roots

The `file` adapter exposes operator-configured logical roots. A root may be a
host directory, an ephemeral temporary directory, or a caller-owned DLFS
drive; a venue with none configured has none. A temporary root,
`{ "temp": true }` with an optional `prefix` and parent `path`, is a fresh
directory made when the root is configured and deleted with its files when the
root is removed or the adapter closes. DLFS roots may be clamped to a
provider-relative subtree:

```json
{
  "file": {
    "roots": {
      "workspace": "/srv/agent-workspace",
      "reference": {
        "path": "/srv/reference",
        "readOnly": true
      },
      "agent-documents": {
        "dlfs": "vault",
        "subpath": "agent-output",
        "readOnly": false,
        "description": "Files created by document-processing agents"
      }
    }
  }
}
```

`subpath` is valid only with `dlfs`. It must be a non-empty relative path and
cannot contain `..`; invalid roots are skipped rather than broadened to the
whole drive. The first authorised write under the root creates the subtree,
and the drive if need be, as the caller's; reads create nothing. It is an
implementation boundary, not part of the client path: callers use
`{ "root": "agent-documents", "path": "report.pdf" }`, while the provider
stores the file at `vault/agent-output/report.pdf`. Because this is DLFS data,
capabilities name the canonical DID-scoped resource
`dlfs/vault/agent-output/report.pdf`, not the configured `file://` alias.

`adapters.file.roots`, in the same shape, replaces `file.roots` when it is
set. Because it is adapter configuration, `v/ops/venue/adapter/configure`
can add, change or remove roots on a running venue: the new roots apply from
the next request, and a root whose configuration is unchanged keeps its
instance, so a temp root keeps its directory and files. A removed temp root's
directory is deleted. A `roots` value that is
not an object is refused, and the roots stay as they were.

```json
{ "name": "file", "config": { "roots": { "workspace": "/srv/agent-workspace" } } }
```

File operations may also address an authorised DLFS path directly without a
configured root: use `dlfs/<drive>/<path>` for the caller's own drive, or
`<ownerDID>/dlfs/<drive>/<path>` with an appropriate cross-user proof. The
same forms are accepted by `file:move` and `file:copy` endpoints.

## Adapter configuration

```json
{
  "adapters": {
    "agent": { "sessionDelete": false },
    "http": { "userAgent": "MyApp/1.0 (+https://example.com)", "allowedHosts": ["intranet.example"], "maxRedirects": 5 },
    "vault": { "drive": "vault" },
    "skills": { "defaultSkillsets": ["w/skills", "v/skills/root"] },
    "orchestrator": {
      "maxItems": 50,
      "maxConcurrency": 8
    }
  }
}
```

Per-adapter settings, keyed by adapter name. Adapters read their *effective*
configuration through `Engine.adapterConfig(name)` — this static block
overlaid by any runtime reconfiguration (see
[Runtime adapter lifecycle](#runtime-adapter-lifecycle)).
Adapter implementers should follow the validation, publication, and private
state contract in [ADAPTERS.md](ADAPTERS.md#lifecycle-and-configuration).

The reserved key `enabled: false` parks an adapter as disabled at
boot: it is offered its settings and installed, so it still owns and
recovers its unfinished jobs, but it is not started: it publishes nothing to
`v/ops/` or `v/info/adapters/`, and does not dispatch. Settings a disabled
adapter refuses are logged and leave it uninstalled until it is enabled. `{"adapters": {"test": {"enabled": false}}}` hides the
test operations; `{"adapters": {"convex": {"enabled": false}}}` removes the
Convex ops. A disabled adapter can be switched on later without a restart
with `v/ops/venue/adapter/enable`. The `kernel` marker identifies adapters the
standard venue commonly depends on; it is informational, not a restriction on
the venue operator's configuration.

Currently defined:

- `vault.drive` — DLFS drive targeted by the drive-free `vault:*` convenience
  operations (default `vault`). It must be a single non-empty drive name without
  `/`, `\\`, or `:`. Because vault content is held in the venue lattice, startup
  warns if the adapter is active without an encrypted Etch policy; configure
  `etch.cipher` and key management before storing sensitive data.
- `agent.sessionDelete` — whether `agent:deleteSession` is available
  (default `true`). Set `false` to disable user-initiated session deletion
  venue-wide; the op then fails with "disabled on this venue".
- `http.userAgent` — the `User-Agent` sent by `http:*` when the caller supplies
  none (default `Covia/<version> (+https://covia.ai)`); an explicit caller
  header always wins. Public APIs such as Wikipedia refuse anonymous clients.
HTTP sends also require ordinary `outbound/http/<method>` authority on the
caller's `outbound` resource. Model harness calls use their controller; model
tools use the agent. This permission does not bypass the address rules below.
See [OUTBOUND.md](OUTBOUND.md), including the breaking `outbound/any` rename.

- `http.allowedHosts` / `http.blockedHosts` — host names exempted from, or
  always refused by, the outbound (SSRF) guard. Every caller-chosen target
  passes it: HTTP, MCP, A2A and model endpoint URLs, relayed Convex peers,
  `did:web` documents, and other venues — grid and remote-agent targets,
  orchestration steps' venues and the publishers of `did:web` asset
  references, whether named by URL or DID. Names match whatever their case and
  with or without a trailing dot. Block wins over allow. Loopback, private,
  shared (`100.64.0.0/10`), link-local, unspecified and `0.0.0.0/8` addresses,
  IPv6 unique local addresses (`fc00::/7`) and IPv6 forms that carry one of
  these IPv4 addresses are refused unless their host is allowed here, so
  federating with a venue on the same machine or a private network needs its
  host listed. The venue itself, and a holder of a venue-issued `admin/outbound/bypass`
  grant on `<venueDID>/outbound`, may have HTTP, MCP, A2A, model, Convex peer
  and venue targets dialled unchecked, every redirect of an `http:*` request
  included; agents, the venue's own included, are checked unless granted it.
  `did:web` documents are checked for every caller. A name that passes is
  held to the same rule for every later lookup, by whichever client, until the
  venue stops or its host is allowed here: the venue's jar makes
  `covia.adapter.GuardedResolver` the JVM's name resolver. If the JVM resolves
  through anything else (`jdk.net.hosts.file` set, or another
  `InetAddressResolverProvider` found first), only allowed hosts pass. The
  guard belongs to the `http` adapter: with it disabled, every such target is
  refused. Both lists are published at `v/info/adapters/http`.
  HTTP, MCP, A2A and model URLs are normalised before checks
  and sent in that form, including literal and encoded dot segments. Ambiguous
  encoded path separators or nested path encoding are refused. This also
  applies with `admin/outbound/bypass`. URL secret placeholders must occur in the path
  or query, and their values must survive normalisation unchanged so that
  reported URLs can still redact them.
- `http.maxRedirects` — the longest redirect chain `http:*` follows (default
  `5`, at most `20`; `0` returns 3xx responses unfollowed). Every hop is
  checked by the SSRF guard as the first request is. Retained secret and OAuth
  headers must also be authorised for each normalised redirect destination;
  a denial stops the request before that hop. Credential headers are dropped
  on a change of origin and are never restored later in the chain. Inline URL
  secrets constrain the whole chain to their granted destinations, even if a
  redirect removes them. A loop or a longer chain fails the request naming
  the chain.
- `http.maxResponseBytes` — the longest response body `http:*` takes, in bytes
  (default `33554432`, 32 MiB; at most 1 GiB). A longer one fails the request.
- `convex.peer` — the Convex peer that `convex:query` and `convex:transact` use
  (default `peer.convex.live:18888`). Choose `local` for the
  [embedded peer](#embedded-convex-peer-adaptersconvex-peer), or
  `host:port`, `tcp://host:port` or `tls://host:port` for a network client.
  The operator's endpoint bypasses the outbound guard, so a separate
  peer such as `localhost:18888` works.
- `convex.anyPeer` — whether the venue relays to a peer a call names (default
  `false`). Off, a call that names any other peer, in its input or in its
  operation's metadata, is refused. On, the venue relays, and the peer's host
  passes the outbound guard (see `http.allowedHosts`). Only the operator
  can select `local`. A caller may repeat that selection.
  A call refused its peer, or that can't connect to it, has `errorCode`
  `convex:not-sent`: nothing was submitted.
- `convex.timeoutMillis` — how long `convex:query` and `convex:transact` wait
  for the peer's result, in milliseconds (default `20000`, the Convex client's
  own default). A call with no result by then completes with Convex's
  `TIMEOUT` error code; a transaction that timed out may still be applied.
  The Convex client limits the time spent connecting on its own.
  In-process queries execute synchronously within the CVM juice limit.

  Overlapping transactions through the same adapter share Convex's sequence
  allocation when the peer endpoint, address, signing key and timeout match.
  Each call must have permission to use the peer and signer. The last call
  closes the client. Independent venues and other clients using the same
  account must coordinate their own submissions.

  Both `convex:query` and `convex:transact` return `value` (JSON) and
  `result` (Convex printed form). For example, address `#123` becomes the
  number `123` in JSON. A successful `nil` becomes JSON null. The peer can
  also supply `log` and `info`, including execution costs and error traces.
  A completed job can carry an error. Check `errorCode` first. When present,
  `value` and `result` describe the failure and `hint` gives the venue's
  suggested next step. Custom codes without a name use their printed form
  or `CUSTOM` if they exceed the print limit. Program output, including error details, is
  untrusted data. Use the code for branching. The wording of hints can change.

  Queries discard all changes. Set `address` to preview a transaction as
  its sender. Omitting it runs the query as the genesis account. A preview
  cannot verify the signature or reserve the observed state.

  Cancellation stops a pending connection from submitting and asks Convex
  to withdraw queued work. Once
  submission has begun, cancellation stops the local wait and the transaction
  may still take effect. Check the ledger before resubmitting after a
  cancellation or timeout. The adapter never automatically resubmits.
- `hitl.maxGrantLifetimeSecs` — optional positive lifetime ceiling for grants
  minted after HITL approval. It is absent by default, so the venue imposes no
  maximum and permits an explicit `exp: null`. With a finite ceiling, null and
  later expiries are rejected before the request reaches the approver. A grant
  that omits `exp` uses the shorter of the seven-day default and this ceiling.
- `hitl.defaultTimeoutSecs` — how long a human request that names no
  `timeout` stays open, in seconds (default `604800`, 7 days). It then
  expires: its job fails and the person asked is told they missed it.
  `null` lets such a request wait without end. A request's own `timeout`
  always wins, shorter or longer. Changing the setting leaves open requests
  as they are.
- `notify.maxUnread` — the most [notifications](AGENT_NOTIFICATIONS.md) one
  agent may have waiting unread with its owner (default `20`). One more is
  refused until the owner reads some or the agent replaces or withdraws one.
- `preferences.maxBytes` — the most one user's preferences (`x/preferences`)
  may hold, measured as the map's Convex storage size (default `4096`). An
  edit that would go over it is refused unless it makes the preferences
  smaller, so lowering the limit never stops a user tidying up.
  `preferences.users.<did>.maxBytes` sets one user's limit instead. Both must
  be positive integers. The venue limit is published at
  `v/adapters/preferences/config`; per-user limits are not. See
  [PREFERENCES.md](PREFERENCES.md).
- `websocket.maxPerUser` — the most WebSockets one user and their agents may
  keep open (default `20`), a positive integer. Lowering it closes none.
  Addresses pass the outbound guard (see `http.allowedHosts`). See
  [adapters/WEBSOCKET.md](adapters/WEBSOCKET.md).
- `orchestrator.maxItems` — maximum number of elements accepted by one
  `foreach` step (default `50`). The complete input is rejected before any
  iteration starts when this limit is exceeded. Set explicitly to `null` for no
  orchestrator-level item cap (normal Convex/JVM representation limits still
  apply).
- `orchestrator.maxConcurrency` — maximum child jobs in process for one
  `foreach` step (default `8`). A step may request a lower value through
  `foreach.maxConcurrency`, but cannot exceed this venue ceiling. The
  orchestrator resolves inputs and issues child invocations serially; only
  waiting for the issued jobs is concurrent.
- `skills.defaultSkillsets` — the skillsets `v/ops/skills/list` searches when a
  caller names none (default `["w/skills", "v/skills/root"]`: the caller's own
  skills first, so they shadow venue skills of the same name, then the venue's
  entry skillset). Point this at your own curated skillset — say
  `["w/skills", "v/skills/house"]` — to make a venue answer discovery from its
  own library. Entries must be paths to *directories of skills*; see
  [SKILLS.md](SKILLS.md) for the skill/skillset distinction.
- `skills.defaultSkills` — individually named skills added to that default
  (empty by default). Entries are paths to *one skill*, or content-addressed
  asset refs.

  Both are validated when set, so a malformed value is rejected with an
  actionable message rather than failing every later `skills` call, and both
  are published at `v/info/adapters/skills` so a client can discover the
  venue's entry point instead of assuming `v/skills/root`.

  These settings govern the `skills` **operation** only. Agents declare their
  own `config.skills` / `config.skillsets` and are unaffected — an agent that
  declares neither has skills switched off deliberately, and a venue default
  must not silently turn them on. A venue that re-curates its library and wants
  new agents to follow should also update the `config.skillsets` in its agent
  templates (`v/agents/templates/*`).

## Cryptography (`crypto`)

The built-in `CryptoAdapter` uses the pinned Convex crypto implementation; no
additional provider configuration or dependencies are needed. Disable with
`adapters.crypto.enabled: false`. Operations live at `v/ops/crypto/<operation>`;
the agent skill is `v/skills/crypto/crypto`, for keys, which opens one skill per
algorithm beside it: `hashing`, `ed25519`, `ecies`, `jwt` and `bip39`. `bip39` in
turn opens `bip39-details` and `slip10`, which explain how phrases and derived
keys are made. `storage-encryption`, also under `v/skills/venue`, explains how a
venue encrypts its store and secrets.

| Operation | Input | Result |
|-----------|-------|--------|
| `hash` | blob `data`, optional string `encoding`, `algorithm` | `algorithm`, native `digest` blob |
| `generate-key` | secret `name`, or `keyring: true` with optional `label`; optional `overwrite` | `secret` (not for the keyring), public `accountKey`, `did` |
| `public-key` | `seed` secret reference | public `accountKey`, `did` |
| `sign` | `seed` reference or held `key`, `data`, optional `encoding` | public `accountKey`, `did`, detached `signature` |
| `verify` | `accountKey`, `signature`, `data`, optional `encoding` | `valid` (false for signature mismatch; malformed input fails) |
| `encrypt` | recipient `accountKey`, blob `data`, optional string `encoding` | native `ciphertext` blob, `encoding: blob` |
| `decrypt` | `seed` reference or held `key`, blob `ciphertext`, optional output `encoding`, destination `name`, `overwrite` | `secret` when a name is supplied, otherwise native plaintext `data` by default; plus `encoding` |
| `generate-mnemonic` | secret `name`, or `keyring: true` with optional `label`; optional `words`, `overwrite` | `secret`, or for the keyring the phrase's `did`; `words`; the phrase is never returned |
| `validate-mnemonic` | `mnemonic` secret reference or held mnemonic | `valid`, without revealing words |
| `derive-key` | `mnemonic` reference or held mnemonic, destination `name` or `keyring: true` (only the keyring for a held mnemonic), optional `label`, `path`, `passphraseSecret`, `overwrite` | `secret` (not for the keyring), public `accountKey`, `did`, effective hardened `path` |
| `jwt-sign` | `seed` reference or held `key`, `claims` map, optional `kid`, destination `name`, `overwrite` | public `accountKey`, `did`, and compact `token` or stored `secret` reference |
| `add-key` | `seed` or `mnemonic`, a reference to your own secret; optional `label`, `overwrite` (replaces the label of one already held) | a key's `accountKey` and `did`, or a phrase's `did` and `words` |
| `remove-key` | held `key` or `mnemonic` | `removed` |
| `list-keys` | optional `did` (default yours), `offset`, `limit` | `keys` (`accountKey`, `did`, `label`, `addedAt`), `mnemonics` (`did`, `label`, `addedAt`), `total`, `offset`, `nextOffset` while more remain |
| `jwt-verify` | `token` or `tokenSecret` reference, trusted `accountKey`, optional `expectedIssuer`, `expectedAudience`, `requireExpiration` | `valid`; on success `header`, `claims`; on rejection `reason` without claims |
| `jwt-decode` | `token` or `tokenSecret` reference | `verified: false`, unverified `header`, `claims`, native `signature` blob |

### Formats and compatibility

- Binary inputs accept native `ABlob` values (including `Hash`, `AccountKey`,
  signatures and `BlobTree`) or hexadecimal strings, with an optional `0x`
  prefix. String `data` defaults to `encoding: hex`; UTF-8 text or base64 must
  be selected explicitly. Encoding applies only to strings; a blob already
  contains the exact bytes. Messages are limited to 1 MiB; ECIES envelopes
  allow the additional 48 bytes of overhead.
- Digests, public keys, signatures, ciphertext and default decrypted data are
  native blobs in adapter results and lattice state. Convex's JSON renderer
  handles their `"0x..."` representation at the HTTP/MCP/model boundary; the
  adapter accepts that representation back without requiring extra conversion.
  Published JSON schemas describe this wire representation as strings, with
  native blob support documented in field descriptions. Text values and
  references use `AString`; Java strings are used at APIs that require them.
- Decrypt defaults to `encoding: blob`. Explicit `utf8`, `hex` or `base64`
  returns an `AString` instead. UTF-8 decoding is strict. With a destination
  `name`, blob mode stores hexadecimal text and reports `encoding: hex`,
  because SecretStore currently stores strings. Explicit `encoding: utf8`
  stores decoded text for downstream operations expecting a text secret.
- `accountKey` inputs (`verify`, `encrypt`, `jwt-verify`) take the public key as
  a blob or hexadecimal string, a `did:key` or a multibase key (`z6Mk…`).
- Ed25519 private seeds and public AccountKeys are 32 bytes; detached signatures
  are 64 bytes. Seeds in the secret store are hexadecimal, compatible with
  `convex:generate-key`, `convex:sign` and `convex:transact`. These are raw keys,
  not PEM, PKCS8, a 64-byte expanded private key, or the 64-byte BIP39 seed.
- Signing covers the exact supplied bytes, without an implicit hash. Convex
  `SignedData` instead signs the CAD3 value hash: obtain the intended value's
  hash and sign those bytes explicitly. JSON text hashing or hashing a complete
  multi-cell transport encoding is not a substitute for the CAD3 value hash.
- Hash algorithms are `sha256`, `sha512`, `sha3-256` (default) and `keccak256`.
  SHA3-256 is the FIPS SHA-3 variant used by Convex; Ethereum's Keccak-256 has
  different padding and produces different hashes. `hash` hashes raw bytes,
  not a CAD3 value. SHA-1 and MD5 are deliberately absent.
- ECIES delegates directly to `convex.core.crypto.ECIES` in Convex 0.8.17 (as of 22 Oct 2026):
  [RFC 9180 HPKE](https://www.rfc-editor.org/rfc/rfc9180) Base mode with
  DHKEM(X25519, HKDF-SHA256), HKDF-SHA256 and AES-128-GCM. Convex converts
  Ed25519 account keys to X25519 using its libsodium-compatible conversion.
  The envelope is `enc[32] || ciphertext || tag[16]`, with empty info and AAD.
  It carries no suite identifier and is not generic secp256k1 ECIES or a
  libsodium sealed box. Integrity is authenticated; sender identity is not.
- English [BIP39](https://github.com/bitcoin/bips/blob/master/bip-0039.mediawiki)
  phrases support 12/15/18/21/24 words (128/160/192/224/256 entropy bits).
  Generation defaults to 12, matching GetMine. Validation checks the word list
  and checksum before derivation; Convex's `BIP39.getSeed` alone does not.
  Full words are required. Case and whitespace are normalised, with NFKD for
  the phrase and optional passphrase. No mnemonic words appear in errors.
- Derivation follows [CAD025](https://docs.convex.world/docs/cad/wallet): BIP39
  PBKDF2-HMAC-SHA512 (2048 iterations, 64 bytes), then Ed25519 SLIP-0010. All
  path components are hardened; `m/44/864/0/0/0` and `m/44'/864'/0'/0'/0'`
  are equivalent. **864 is Convex's official SLIP-44 coin type**, used only
  as the default. Derivation accepts any valid SLIP-10 path, without restricting
  the purpose, coin type or path shape to BIP44 or Convex.
  Default account 0 matches Convex CLI and GetMine venue
  identity. GetMine install DID uses account 1 (`m/44/864/1/0/0`). Both use an
  empty BIP39 passphrase. Explicit `m` selects the master for legacy recovery;
  it is never selected as a fallback for an invalid path. Indexes must be
  0..2147483647, with at most 255 components.

The CAD025 web page's test vector currently prints path `m/44/864/1234/0/1`
with expected seed `2172bb...`, but Convex's `SLIP10Test.testCAD25` uses
`m/44/888/1234/0/1` for that expected seed. The 864 path yields `23a427...`.
Adapter tests pin both results and the account-0 and account-1 vectors;
the default remains coin type 864.

### Agent workflows and secret boundaries

#### JWTs

`jwt-sign` uses Convex's Ed25519 JWS format (`alg: EdDSA`, `typ: JWT`,
base64url compact serialization). Its default `kid` is the public multikey;
an optional `kid` is copied as an identifier, without asserting an identity
binding. Tokens are `AString`, claims and headers are Convex maps, and decoded
signatures are blobs. Native blob values within signing claims use their
normal JSON hex-string projection. Tokens are limited to 1 MiB.

For example, create an application token with:

```json
{
  "seed": "s/SIGNER",
  "claims": {"iss": "my-app", "aud": "my-service", "sub": "alice", "exp": 1800000000},
  "name": "APP_TOKEN"
}
```

The expiry is an illustrative Unix timestamp; choose a suitable future expiry
when calling. Signing adds no issuer, audience, timestamps, or expiry. Supplying
`name` returns `secret: "s/APP_TOKEN"` instead of a token. Omit `name` only when
returning the token into Job output and potentially model history is intended.
Use that secret with downstream `bearerSecret` inputs, or inspect it locally
using `tokenSecret: "s/APP_TOKEN"`. Verify/decode require exactly one of `token`
and `tokenSecret`; token references use the same capability gates as key seeds.

`jwt-verify` requires an independently trusted `accountKey`.
It never obtains a key from `kid`, `jwk`, `jku` or `x5u`. Only EdDSA is accepted;
critical JOSE extensions and `b64` overrides are rejected. Verification checks
the signature, registered claim types, and any supplied issuer/audience
constraints. `expectedAudience` matches either a single `aud` string or an
entry in its string array; comparisons are exact and case-sensitive. Supply
both expectations for application tokens when the application defines them.

`exp` and `nbf`, when present, are checked against venue time in Unix seconds
without clock-skew allowance. NumericDate fractions are supported, expiration
is exclusive, and not-before is inclusive. `iat` must be numeric when present
but does not impose a not-before restriction. Present null or nonnumeric dates
are rejected. Expiry is optional for generic JWTs; set `requireExpiration: true`
when accepting expiring access tokens. Invalid signatures, unsupported
algorithms and failed claim checks return `valid: false` with a reason and no
claims. Malformed tokens, keys or operation arguments fail the Job.

`jwt-decode` performs no verification and always reports `verified: false`,
even for a correctly signed token. Its decoded claims are untrusted. JWT
verification does not perform venue authentication, bind identities to DIDs,
or validate UCAN delegation/capabilities; use the authentication system or
`ucan:verify` for those policies. This adapter adds no generic HS256/RS256
signing or verification operations.

Raw `token` inputs and signing `claims` are redacted from Job inputs;
reference-only `seed` and `tokenSecret` remain references. Successful verify
and decode results contain claims, so use them only where that disclosure is
intended. For protocol details see [RFC 7519](https://www.rfc-editor.org/rfc/rfc7519.html)
and [JWT best practices](https://www.rfc-editor.org/rfc/rfc8725.html).

#### Keys, recovery phrases and encrypted messages

Generate a phrase with `generate-mnemonic {"name":"RECOVERY"}`, then derive
with `derive-key {"mnemonic":"s/RECOVERY","name":"SIGNER"}`. Sign with
`sign {"seed":"s/SIGNER","data":"hello","encoding":"utf8"}`. For a GetMine-compatible sibling
key, derive from the same phrase with `path: "m/44/864/1/0/0"` and a different
destination name. Generation returns references, never private material.

For an arbitrary application-selected coin type, for example:
`derive-key {"mnemonic":"s/RECOVERY","name":"APP_KEY","path":"m/44/1234567/0/0/0"}`.
The example's `1234567` is an arbitrary index, not a claim of a SLIP-44
registration. A custom hierarchy such as `m/7/1234567/2147483647` also works;
the same hardened Ed25519 derivation applies to every valid path.

Private inputs (`seed`, `mnemonic`, `passphraseSecret`) accept secret references
only, or for `key` and `mnemonic` a held key or phrase (below). Import through the existing secret-store boundary, not through crypto
tool arguments or prompts. Resolution uses `Engine.resolveSecret` with the
request context. Own-user access follows the existing secret-use rules;
cross-user references require `secret/use`, and URL-bound grants cannot be
used for local crypto because there is no outbound destination. Generated
secrets use the same `secret/write` check and atomic collision protection as
`secret:set`. Replacing a secret requires `overwrite: true`. Every crypto
operation also requires invocation authority.

For sensitive decrypted data, supply `name` so plaintext is written directly
to the secret store. **Without `name`, decrypted plaintext is returned and may
be persisted in Job output or agent history.** Signing and encryption declare
`data` as a secret field for Job input redaction; this does not remove data
already placed in an agent prompt. Private-key references remain references
in records. No resolved private key, phrase or passphrase is copied to output.

SecretStore encryption protects material at rest under the venue identity;
this is not an HSM or isolation from the venue process/operator. Java and the
upstream crypto APIs use immutable strings and managed memory, so the adapter
does not promise deterministic memory erasure. Human recovery-phrase display
and backup/export require a separate trusted interface; these agent operations
do not expose plaintext phrases or enable `secret:extract`.

#### Held keys

A keyring holds keys and phrases the venue uses for an identity but never
returns ([HELD_KEYS.md](./HELD_KEYS.md)). `add-key {"seed":"s/SIGNER"}` copies
a seed from one of your own secrets into your keyring; delete the secret if the
keyring copy should be the only one. `generate-key {"keyring":true}` makes a
key there whose private half nobody ever sees. Name a held key by its
`did:key`, multibase key or `0x` account key, as in
`sign {"key":"did:key:z6Mk…","data":"0x…"}`, or another holder's as
`<did>/x/crypto/keys/<key>`. Each use needs its `key/…` ability on the key by the
standard capability rules: your own authority covers your keyring, a
delegate acting as you under `admin/sudo` included, and caps and grants work
as for any resource, so a grant of `*` over a namespace includes its keys. An agent has a keyring of its own, under its own
DID, which goes when the agent is deleted. A phrase kept with
`generate-mnemonic {"keyring":true}` derives keys only into its holder's
keyring. A did:key that holds its own key signs `auth:identity-token` for
itself and the identities nested below it; `ucan:issue` and `convex:transact`
take a held `key` too.

## Connected accounts (`adapters.oauth`)

The `oauth` adapter holds OAuth 2.0 grants on behalf of venue users so an
agent can call a provider's API as the user — Gmail, Microsoft Graph, GitHub,
anything that speaks OAuth 2.0. This is not login: login OAuth (`auth.oauth`)
proves who a caller is; a *connection* is a grant to act on the user's data
at a provider, obtained under the caller's venue identity. Connections are the
`oauth` adapter's own state, their tokens sealed under the venue's secret store
keys; they are not in the user's secret store, so no secret operation lists,
replaces, extracts or deletes them, and no operation returns a token. Grants an
earlier venue kept there as `oauth/<provider>` move on first access; one that
cannot be read is refused with a reason and left where it was. The public
principal has none.

```json
{
  "adapters": {
    "oauth": {
      "providers": {
        "google": {
          "clientId": "1234-abcd.apps.googleusercontent.com",
          "clientSecret": "s/GOOGLE_OAUTH",
          "scopes": ["https://www.googleapis.com/auth/gmail.readonly"]
        },
        "my-idp": {
          "clientId": "covia",
          "authorizationEndpoint": "https://idp.example/oauth2/authorize",
          "tokenEndpoint": "https://idp.example/oauth2/token",
          "revocationEndpoint": "https://idp.example/oauth2/revoke",
          "scopes": ["read"],
          "pkce": true,
          "params": { "audience": "https://api.example" }
        }
      },
      "returnTo": ["tau://connected"],
      "pendingTtlSecs": 600
    }
  }
}
```

- `providers.<name>` — a client id, an `s/NAME` reference to the client
  secret stored as the venue identity (omit for a public PKCE client — never
  a literal), endpoints (filled in for the `google`, `microsoft` and `github`
  presets; `https` only, plain `http` for loopback test providers), default
  `scopes`, `pkce` (default on) and extra authorisation `params` (Google's
  preset already sends `access_type=offline&prompt=consent` so a refresh
  token is issued). `redirectUri` overrides the venue's own callback URL.
- The venue's callback is `<baseUrl>/auth/connect/<provider>/callback`;
  register it with the provider's client. A local venue uses a loopback URL,
  which Google accepts for a "Desktop app" client on any port.
- `returnTo` — URL prefixes of the apps a connect may name to send the
  browser back to after approval, with the completion code added as
  `?code=`. List only apps that complete the connect under their own
  sign-in. A prefix matches up to a path, query or fragment boundary, and
  venue paths are never allowed.
- `pendingTtlSecs` — how long a started connect may wait for approval, and
  an approved one for completion (default 600).

Flow: `v/ops/oauth/connect {provider, scopes?, returnTo?}` returns the URL
the user opens. Approval at the provider connects nothing by itself. The
venue has no browser session, so the callback cannot tell whose browser it
is in. Instead it consumes the one-time state (PKCE, bound to the caller)
and gives the browser a one-time completion code. The browser takes the code
to the `returnTo` app, or without one the page shows it, naming the venue
account it connects to, for the user to give to the app that asked.
`v/ops/oauth/complete {code}`, from the account that started the connect,
exchanges the provider's code and stores the grant. Any other account is
refused and the code is used up. A completion code lapses after
`pendingTtlSecs`, and in practice sooner, when the provider's own code
expires. A completion for an account deleted since the connect began stores
nothing and revokes what it was issued.
`http:get` / `http:post` with `bearerSecret: "oauth/<provider>"` then attach a
fresh access token — refreshed when expired — that never reaches a model or a
job record. `oauth:status` lists connections without tokens;
`oauth:disconnect` forgets the grant and revokes it where the provider
supports it. A refresh in flight never brings back a disconnected grant or
replaces a newer one. A connection whose tokens fail their integrity check,
as after damage or a misconfigured venue key, is refused as the venue's own
failure when used and logged for the operator; connecting again replaces it,
and disconnecting forgets it unrevoked. Deleting an account
(`user:delete`) deletes its connections and revokes their grants
the same way, once: a provider that refuses or cannot be reached keeps a grant
the venue no longer holds. Providers and default scopes are published at
`v/info/adapters/oauth`; the `v/skills/auth/oauth` skill teaches agents the
flow.

A connection is the resource `<did>/x/oauth/<provider>`, in the adapter's own
`x/` space, which its owner holds outright. The `bearerSecret` reference stays
`oauth/<provider>`. A capability-scoped caller such as an agent needs, on the
resource:

- `oauth/use` to attach its token, which an `nb.url` caveat limits to a
  destination;
- `crud/read` for `oauth:status` (on `x/oauth/` to list them all);
- `oauth/connect` (for `oauth:connect` and `oauth:complete`) and
  `oauth/disconnect`, which a `crud` grant does not cover;
- or `oauth`, which covers all of these.

Provider policy is the operator's problem, not the venue's: Google's Gmail
scopes are *restricted*, so a production client needs Google's verification,
and an unverified client runs in testing mode with named test users and
seven-day refresh tokens.

## Login with an external provider (`auth.oauth`)

Sign-in via Google, Microsoft or GitHub. This is separate from outbound
connected accounts (`adapters.oauth`) and the venue authorization server
(`auth.oauth.provider`).

```json
{
  "baseUrl": "https://venue.example.com",
  "auth": {
    "loginRedirectUris": ["https://app.example.com/callback"],
    "oauth": {
      "google": { "clientId": "1234-abcd.apps.googleusercontent.com", "clientSecret": "s/GOOGLE_LOGIN" },
      "microsoft": { "clientId": "...", "clientSecret": "s/MICROSOFT_LOGIN", "tenantId": "11111111-1111-1111-1111-111111111111" },
      "github": { "clientId": "...", "clientSecret": "s/GITHUB_LOGIN" }
    }
  }
}
```

Configure only the providers you use. Each needs both `clientId` and
`clientSecret`. An `s/NAME` secret-store reference is preferred; existing literal
secrets remain accepted. Secret references resolve at token exchange, so the
secret must exist before the first login. Microsoft requires an explicit tenant
UUID; `common`/`organizations` and implicit admission of arbitrary tenants are
not supported. The tenant determines both the endpoints and expected issuer.

Register `<baseUrl>/auth/<provider>/callback` with the provider. `baseUrl` must
use HTTPS; HTTP is allowed only on loopback for development. `/login`,
`/auth/{provider}`, callbacks and `POST /auth/exchange` are registered only when
at least one provider is configured.

The venue uses authorization code + S256 PKCE for all three providers, with an
independent random, single-use state bound to an HttpOnly, SameSite=Lax browser
cookie (Secure and `__Host-` prefixed on HTTPS). OIDC callbacks also require the
original nonce and a valid signed ID token; a rejected or missing ID token never
falls back to user-info. Google and Microsoft share the Nimbus OIDC validator
with direct provider-token authentication. GitHub uses its numeric user ID and
does not assert verified email from its `/user` response.

**Frontend handoff:**

1. Generate a PKCE verifier and corresponding S256 challenge, and a fresh client
   state. Keep the verifier and state private to the initiating client.
2. Navigate to `/auth/<provider>?redirect_uri=...&state=...&code_challenge=...&code_challenge_method=S256`.
   The destination must exactly match an entry in `auth.loginRedirectUris`.
   Entries are absolute HTTPS URLs (HTTP only on loopback), with no query,
   fragment or user-info. No origin-wide or implicit same-venue allowance exists.
3. The callback redirects to that destination with `code` and the original
   client `state`. Validate state before exchanging the code.
4. POST form-encoded `code`, `code_verifier` and the identical `redirect_uri` to
   `/auth/exchange`. The response is the existing `{token, did}` JSON shape.
   A cross-origin browser client needs the normal configured CORS access;
   a frontend backend may perform the exchange instead. The code expires after
   60 seconds and every exchange attempt consumes it.

Without a frontend destination, the browser-bound callback returns the same
JSON directly. Credentials never appear in redirect URLs. Responses are
`Cache-Control: no-store`; clients must not persist bearers in browser local
storage. The browser cookie is only login-transaction binding: it does not
authenticate later API requests. Transactions expire after five minutes; both
transactions and handoff codes are bounded, process-local and lost on restart.
A multi-node deployment must route a transaction and its exchange to the same
node. These are not replicated or managed auth sessions.

**Identity and migration:** new external accounts use a stable lattice record
key derived from the canonical `(issuer, subject)` pair. The method-owned
`externalIdentity` map stores `{provider, iss, sub}` on the account record;
email/name are mutable metadata, and only explicitly verified OIDC email is
retained. Changing email preserves the venue DID. Another issuer or subject
with the same email creates a separate account, never an automatic link.
Existing email-based records are not migrated automatically. Potential legacy
matches require independently authenticated owner/operator confirmation before
an identity binding can be installed; no self-service linking/migration endpoint
is implemented yet. Ambiguous bindings fail closed.

**Compatibility changes:** replace `auth.loginRedirectOrigins` with exact
`auth.loginRedirectUris` (the old option fails startup), configure the Microsoft
tenant, and update frontend clients from `?token=...` to the code exchange above.
Direct provider tokens must contain required OIDC claims and match an existing
issuer/subject binding; email-only matching is removed. The current issued
credential is still a venue JWT with no central session revocation or assurance
policy. `LoginProviders.issueCredential` is the narrow future integration point;
#297 tracks managed sessions and evidence policy, and #298 retains explicit
linking/migration and multi-tenant login work. Explicit `auth.methods` selection
still rejects these legacy venue JWTs of unknown originating method.

## OAuth authorization server (`auth.oauth.provider`)

The venue can act as an OAuth 2.1 authorization server so a third-party or MCP
client obtains a bearer to act as a venue user through the standard
authorization-code + PKCE flow. This is the mirror of connected accounts
(`adapters.oauth`, which makes the venue an OAuth *client*): here the venue is
the *provider*. The access token it issues is the same venue-signed JWT the
login flow mints, so every venue surface accepts it directly — the resource
server and the authorization server are one venue, which is why the MCP
protected-resource metadata (`/.well-known/oauth-protected-resource/mcp`) can
now name this server in `authorization_servers`.

```json
{
  "auth": {
    "oauth": {
      "provider": {
        "enabled": true,
        "accessTokenTtlSecs": 3600,
        "clients": {
          "my-web-app": {
            "name": "My Web App",
            "redirectUris": ["https://app.example/oauth/callback"],
            "secret": "s/MYAPP_OAUTH_SECRET",
            "scopes": ["read", "write"]
          },
          "my-cli": {
            "redirectUris": ["http://127.0.0.1/callback"],
            "public": true,
            "scopes": ["read"]
          }
        }
      }
    }
  }
}
```

- `clients.<id>` — a registered client. `redirectUris` is an exact allowlist
  (a loopback URI matches any port, per RFC 8252, so a native client may use
  an ephemeral port); a confidential client sets `secret` (an `s/NAME`
  reference stored as the venue identity, never a literal), a public client
  sets `public: true` and authenticates by PKCE alone. `scopes` bounds what
  the client may request; `name` is for display.
- `accessTokenTtlSecs` — access-token lifetime (default 3600, 60–86400).
- `issuer` — the stable issuer identifier; defaults to the venue `baseUrl`, or,
  when that is not fixed (an ephemeral port, or a proxy that sets `Host`),
  is derived per request from the forwarded scheme and host.

Endpoints: `/.well-known/oauth-authorization-server` (RFC 8414 metadata),
`/oauth/authorize`, `/oauth/token`, `/oauth/revoke` (RFC 7009). PKCE with
`S256` is required for every client and `response_type=code` is the only
response type (OAuth 2.1). The resource owner authenticates at `/oauth/authorize`
by presenting a venue bearer — Covia has no cookie session, so a browser
consent page is deliberately out of this first cut; a first-party app that
already holds the user's venue bearer drives the flow and hands the resulting
code to the client.

**Trust model.** An issued token authenticates as the resource owner with the
user's authority; the granted `scope` rides on the token for audit but does
not yet narrow it to attenuated capabilities — that is the next step. Clients
are operator-registered with allowlisted redirect URIs and PKCE, so this is a
registered-client model, not open registration. Refresh tokens and
authorization codes are held in memory, so a venue restart invalidates
outstanding refresh tokens (clients re-authorize); persistence is a follow-up.

## Explicit private runs

```json
{
  "enablePrivateJobs": true
}
```

Allows a caller to set `private: true` on `/api/v1/run`, or use the SDK's
`runPrivate` method. This forces the internal Job wrapper to remain transient,
even for a mutating, unclassified, or lifecycle-bearing operation. The call
returns only the result and must remain connected through completion: there is
no persistent Job ID to poll or recover. Operation side effects are unchanged;
only the enclosing Job record is omitted. The setting is off by default and a
private run fails rather than silently creating a durable Job when it is off.

`/invoke` always creates a durable Job and rejects `private: true`.

## Result-oriented operation runs

`POST /api/v1/run` waits for an operation and returns its output directly. It
is distinct from `POST /api/v1/invoke`: invoke always creates a durable Job and
returns that Job, even when `wait` is used. Run still executes through a Job
internally, but does not expose the Job handle to the caller.

Operations explicitly declaring `operation.readOnly: true` use a transient,
non-persisted Job for `run` and `invokeInternal` by default. Mutating or
unclassified operations invoked through `run` remain durable. An operation can
declare `operation.internal: false` when its lifecycle itself must be recorded
(for example, a human-in-the-loop request); this forces a durable Job on both
result-oriented paths unless the caller explicitly requests a private run on a
venue with `enablePrivateJobs: true`.

Operators can force read-only runs and internal calls to be recorded:

```json
{
  "recordReadOnlyOperations": true
}
```

This option is off by default. It does not change `/invoke`, which is always
recorded.

Agents' tool calls are internal calls, unrecorded unless the operation says
otherwise. `recordToolCalls: true` records every agent's tool calls from the
start, for agents that do not set their own `config.recordToolCalls`. It is
off by default: a call is then recorded only if it outlasts the agent's
`toolCallTimeoutMs` (see the agent-side bounds under
[LLM providers](#llm-providers-langchain)).

## Limit on tool calls in a turn

`maxToolIterations` (default 100, minimum 1) is the most rounds of tool calls
an agent makes in one turn; a reply that asks for several tools is one round. A
turn that reaches it fails, and the agent carries on with its next work. It
stops a runaway loop, so set it to what the venue can afford: every round sends
the conversation to the model again.

```json
{ "maxToolIterations": 100 }
```

An agent's own `config.maxToolIterations` takes precedence, higher or lower
(`agent:create`, `agent:update`). A goal-tree agent counts each goal by
itself, and does not read the venue's setting: a goal gets 50 rounds unless the
agent's config says otherwise.

## Scheduler

A scheduled event (`scheduler:schedule`) fires as a transient Job by default —
no record beyond the log — which suits chatty machinery such as agent wakes.
A caller can ask for a durable Job per fire with `track: true` on the event;
the venue decides what happens when the caller says nothing, and may override
the caller altogether. The venue also bounds how many due events it starts at
once:

```json
{
  "scheduler": {
    "trackJobs": false,
    "forceTrackJobs": false,
    "maxConcurrency": 2
  }
}
```

- `trackJobs` — the default for events that did not set `track`. Off by
  default.
- `forceTrackJobs` — every scheduled fire is a durable Job whatever the event
  asked for. Off by default. Use it where an audit trail of all scheduled
  work is required.
- `maxConcurrency` — how many due events the venue starts at once, at least 1;
  2 by default. Due events start in time order, and the rest wait in the
  schedule, still cancellable, until a place frees. An event holds its place
  until its operation has been invoked, not until its Job finishes, so a long
  job does not hold one. Agent wakes and HITL timeouts count like any other
  event.

`trackJobs` and `forceTrackJobs` are resolved at fire time, so changing them
covers events already queued. A tracked fire is recorded in the owner's job history; on a recurring
event its ID is reported as `lastJob` by `scheduler:list` / `GET
/api/v1/schedules` — read that Job for the outcome. The scheduler itself keeps
no execution history. See `GRID_SCHEDULER.md` §7.

## DLFS WebDAV

```json
{
  "webdav": { "enabled": true }
}
```

Mounts WebDAV at `/dlfs/` for file access to DLFS drives. Off by default. The
venue does not authenticate these requests: each acts as the venue's public
identity, outside the `dlfs` operations' capability checks. Whoever enables it
controls access in front of `/dlfs/`.

## MCP tool bridging

```json
{
  "mcp": {
    "servers": {
      "github": { "url": "https://mcp.github.example", "auth": "s/GITHUB_MCP_TOKEN" }
    }
  }
}
```

Bridges external MCP tools into the catalog (#80): they materialise as
ordinary operations — capability grants, gates, job records and schema
validation all apply because they are ordinary ops. **The tool is the
entity**; the server is just where it lives. Two management styles:

- **Curated** (`v/ops/mcp/add-tool {server, tool, path, auth?, name?,
  description?, default?}`): one tool at a caller-chosen catalog path.
  Groups are just paths — `o/research/search_papers` and
  `o/research/github_search` can point at different servers with different
  auth. Registry-free (the asset is self-contained); remove with
  `covia:delete` on the path — nothing resurrects it. `name`/`description`
  overrides are yours and survive refresh. `default` purpose-shapes the
  tool with argument defaults (any value types; defaulted keys leave
  `required`; generic `operation.default` mechanism — `docs/OPERATIONS.md`
  §5): a generic five-field `create_issue` becomes a two-field
  `report_bug`.
- **Mirrored** (`v/ops/mcp/add-server {name, url, auth?, scope?}` /
  `remove-server`): ALL of a server's tools under `o/mcp/<server>/` (or
  `v/ops/mcp/<server>/` at venue scope), registry entry for bookkeeping.
  Config-declared servers (above) mirror at venue scope on boot —
  best-effort per server; one that is down logs a warning and the last-known
  catalog persists.

The venue keeps its connection to a server, one for each credential, for later
calls. It closes one that has gone unused for five minutes, and all of a
mirrored server's when it is removed or refreshed, once the calls running over
them have finished; the next call connects again.

A call to a tool on another server waits for as long as the tool runs: MCP
leaves that to the sender, and a tool that works through an agent or a person
can take minutes or more. The call is its job, as any operation's is. An agent
that made it carries on after its own `toolCallTimeoutMs` and is given the
outcome when it comes ([AGENT_LOOP.md §3.4.2](AGENT_LOOP.md#342-deferred-results)),
and cancelling the job ends the wait.

```json
{
  "mcp": {
    "outboundToolCallTimeout": 3600000
  }
}
```

- `outboundToolCallTimeout` (ms, default an hour) is the most the venue waits
  for a tool's answer. Connecting to a server and listing its tools wait ten
  seconds.
- A call that is cancelled, or passes that limit, is cancelled at the server
  with `notifications/cancelled`. Whether the tool then stops is the server's
  to decide.
- A call that ends without an answer says whether the tool may have run.
  `errorCode` `mcp:not-sent`: no MCP session was opened, so the call and its
  input were never sent and calling again is safe. A server that was reached
  but did not complete the MCP handshake has received that handshake, with the
  venue's credential for it. `mcp:no-response`: the call was sent, and
  the connection broke, the limit passed, or what came back was an HTTP error
  or not MCP, as from a gateway that gave up waiting (502, 504), so the tool
  may have run or still be running. `info` holds the `server`, as its origin.
  A refused credential (401, 403) stays `mcp:credential-refused`.
- A server that has restarted no longer holds the venue's session. It refuses
  the next call unrun, which fails saying so and can be made again; a call it
  had accepted before fails with `mcp:no-response`.
- An answer lost on the way is not noticed before the limit: a server, or a
  proxy in front of it, that closes the call's stream without answering leaves
  the call waiting. Its caller is not held up meanwhile, and can cancel it.

`v/ops/mcp/refresh` follows the same split: `{name}` reconciles a mirror
fully (vanished tools deleted); `{path}` refreshes curated tools in place —
schemas/annotations update, name/description untouched, vanished tools
**reported in `missing`, never deleted**. Exactly one of `name`/`path`.

Destination paths under the caller's own `o/` need nothing extra. Venue-side
targets (`v/ops/...` or `scope: "venue"`) are written as the venue, so they
are venue administration: they need venue authority
([VENUE_AUTHORITY.md](./VENUE_AUTHORITY.md#how-it-works-today)) for
`mcp/manage` on `<venue DID>/v/mcp`. A user's own unrestricted authority is
not enough.
Server URLs pass the same SSRF validation (and operator allow/block lists) as
the http adapter. `auth` should be a secret reference (`s/<name>`, stored via
`v/ops/secret/set`; bare refs are stored DID-qualified to the registrar) —
resolved at call time, never persisted raw; raw tokens warn. A connected
account (`oauth/<provider>`) is not supported there and is refused.

Bridged assets are self-contained — a hand-authored asset with
`operation: {adapter: "mcp:tools:call", remoteToolName, server, auth?}` works
without any registry entry. The bridged op's declared input IS the tool's own
schema, so the invocation input is passed directly as the tool arguments.
Failures are LLM-diagnosable at the point of use: a remote tool-level error
(`isError` per the MCP spec) fails the job with the remote error text;
transport failures name the tool, server and root cause with a remedy;
text-only tool results are preserved (structured content wins when present).

## LLM providers (langchain)

`v/ops/langchain/*` inputs carry `model` / `url` / `apiKey` / `maxTokens` /
`temperature` / `topP` / `providerOptions` / `modelOptions` / `tools` / `responseFormat`.
`temperature` and `topP`
pass through to every provider (#218 — accepts integer or double, so
`temperature: 0` works for deterministic extraction on models which support
it; leave temperature unset for Claude 5 adaptive thinking), and so does
`maxTokens`, the most tokens a reply may take, under each provider's own name
for it (#862). Anthropic requires a limit, so its operation metadata supplies an
overridable default of 8192; a model preset may override that default, and
explicit caller input wins over both. Elsewhere the provider's own limit stands
when none is given. A setting the provider cannot take fails the call before
anything is sent, and `agent:create`, `agent:update` and `agent:updateSession`
warn about it ([MODELS.md §5.3](MODELS.md#settings-every-provider-shares)).
Agent config forwards `maxTokens`, `temperature`, `topP`, `cache`, and
`providerOptions` and `modelOptions` to each level-3 call. `providerOptions` is an opaque map of
provider-native request fields for hosted providers; for example Claude 5 can
take `{"thinking":{"type":"adaptive"},"output_config":{"effort":"low"}}`.
`modelOptions` overrides individual inference defaults from the selected model's
`model.options`. Anthropic supports `nativeSystemMessages`, `cacheTtl` (`5m` or
`1h`), `automaticCaching`, and `thinkingPrefixMismatch` (`provider`, `error`,
`drop`) through LangChain4j. Current Claude presets use native system messages,
five-minute explicit caching, and dropping thinking whose signed prefix no
longer matches. Claude models through OpenRouter are cached with OpenRouter's
automatic caching. `cache:false` disables all caching. Compaction, inline tool
changes and full cross-turn thinking preservation remain disabled pending
upstream support. See [MODELS.md §5.3](MODELS.md#53-inference-options-and-upstream-support)
for defaults and the upstream audit. These are presets and call parameters;
use a capability gate for limits.

`defaultLlmOperation` selects the operation used when an agent config does not
name one, with or without a `systemPrompt`. An agent created with a `systemPrompt`,
or with no config, by anyone but an agent, has the default of that moment written into its config, so
changing the setting later moves only agents whose config still names none. One an agent creates runs on
its creator's model instead ([MODELS.md](./MODELS.md), §3). The built-in fallback is the model operation
`v/models/anthropic/claude-sonnet-5-6`. Standard agent templates are
provider-neutral, so a later config layer can choose any provider or model
operation without copying the template. `v/ops/langchain/models` walks the
`v/models/` catalog and reports caller-relative provider readiness, model
operation paths, balanced defaults, and workload recommendations (for example
`economical`, `quality`, or `coding`).
The built-in balanced defaults are Sonnet 5.6, GPT-6.1 Terra, Gemini Helium,
DeepSeek Flash, Grok 4.3, Mistral Large (`mistral-large-latest`) and, for
OpenRouter, `openrouter/auto` (any vendor-prefixed OpenRouter model id works).
These choices live in `adapters/langchain/model-catalog.json`; they are
operation presets, not allowlists, so callers may still override the model id.
Any restriction belongs in a capability gate.

Ollama base URL resolution (#224): explicit input `url`, then venue config
`adapters.langchain.ollamaUrl`, then the `OLLAMA_BASE_URL` environment
variable, then `http://localhost:11434`. Keep agents topology-agnostic —
only the venue deployment knows where Ollama lives (a Dockerised venue
typically needs `http://host.docker.internal:11434`, with Ollama started as
`OLLAMA_HOST=0.0.0.0 ollama serve`). A connect failure names the resolved
URL and this knob instead of a bare ConnectException.

Agent-side bounds: a level-3 LLM call may be silent for the agent's
`llmTimeoutMs` (default 300s, minimum 1s), and is cancelled then, closing the
connection to the provider; that fails the work the agent was doing, and the
agent carries on with the rest. Provider bytes restart the count, including
keep-alives. Downstream disconnect probes on a marked SSE relay are excluded
(see [MODELS.md](MODELS.md), `Covia-Relay-Probe`). A model operation called without
an agent has no limit of its own. A refused key or missing model suspends
the agent with its queued work kept (`docs/AGENT_LOOP.md` §3.4). Each tool
call is bounded by `toolCallTimeoutMs`
(default 300s, minimum 1s). A tool call still running at its limit is not
cancelled: the model is told the recorded job it is running as, and in a
session its outcome arrives when it ends, after a restart too
(`docs/AGENT_LOOP.md` §3.4.2): as a message, or as a tool result where the
model's `lateToolResults` option says `"tool"` (`docs/OPERATIONS.md`). `recordToolCalls: true` in an agent's config
records each of its tool calls from the start; unset, the venue's
`recordToolCalls` applies.
A reply carries `finishReason`, why it ended in OpenTelemetry's GenAI
vocabulary (`stop`, `length` or `tool_call`), and `providerFinishReason`, the
provider's own value, when the provider reports them. A `length` reply is
incomplete: both agent runtimes discard its partial content and tool calls,
retry once with a concise-response diagnostic, and fail clearly if the retry
is truncated again. A response that holds no answer is not a reply, and the
model call fails with a reason naming the provider, and its own value where it
gave one: one the provider declined to give (an Anthropic refusal, an OpenAI
refusal or content filter), or one it ended without an answer (a provider
`error`, or an OpenAI-format response with no choices). The model's
`emptyResponse` option says how a response with no text and no tool calls
after a normal stop is read ([MODELS.md §5.3](MODELS.md#53-inference-options-and-upstream-support)).
A failed model call fails the task or chat the agent was answering, and the
agent carries on.

## Venue modules

```json
{
  "modules": [
    "modules/covia-sql-<version>-module.jar",
    { "path": "modules/other.jar", "sha256": "9f2a..." }
  ]
}
```

External adapter jars loaded at boot (#226) — heavyweight or optional
adapters stay out of covia.jar. A module is a self-contained shaded jar
compiled against `venue` (provided scope) declaring its adapters via
`META-INF/services/covia.adapter.AAdapter`; its adapters are ordinary
adapters (catalog, `/v/info/adapters`, caps/gates/defaults all apply). Each
module gets a split-delegation classloader: parent-first for
`covia.*`/`convex.*`/JDK/SLF4J (shared cell types + logging), child-first
for everything else (dependency isolation). `sha256` pins content; boot
fails fast on any load error. Loaded modules are listed at
`v/info/modules/<name>` (`{name, path, sha256?, adapters}`), and each module
adapter's `v/info/adapters/<name>` summary names its owning `module`.
A module adapter takes its settings from `adapters.<name>`, is switched off by
`adapters.<name>.enabled: false`, and is left failed like any adapter when it
refuses its settings or cannot start, such as when an optional native runtime
is missing.

Modules can also be loaded and unloaded on a running venue — see
[Runtime adapter lifecycle](#runtime-adapter-lifecycle). Off by default;
`modules` remains the boot-time, restart-surviving declaration.

### Using released modules from an embedded host

Shaded module jars (`covia-<module>-<version>-module.jar`) are GitHub Releases
artifacts, each paired with a `.sha256` checksum file; they are not published
to Maven Central. For hosts that compile against a module's classes, Maven
Central carries the slim jar, sources and javadoc of the modules
[BUILD.md](../../BUILD.md#publishing-to-maven-central) lists. Do not put either
the slim jar or the shaded module jar on the host application classpath.

Download the module jar from the release matching the venue version in use,
verify the checksum, package it with the application, place it in the
application's data or module directory at install time, and supply its
filesystem path in `modules` before creating the `Engine` — pinning
`modules[].sha256` to the published checksum. A host that deliberately loads
after startup can call the existing `Modules.load(engine, path, sha256)`
API with the same jar. Both routes retain the module classloader's dependency
isolation and require no venue-side Maven resolver.

For example, fetching the Telegram module for release `$v`:

```bash
base=https://github.com/covia-ai/covia/releases/download/$v
curl -fsSLO "$base/covia-telegram-$v-module.jar"
curl -fsSLO "$base/covia-telegram-$v-module.jar.sha256"
sha256sum -c "covia-telegram-$v-module.jar.sha256"
```

Checksum files from 0.9.8 onwards name the bare jar; those of 0.9.7 and
earlier embed a build path, so compare their hash column by hand.

First module: **covia-sql** (#227) — `v/ops/sql/query` / `v/ops/sql/execute`
over venue-local convex-db databases (per-user, lattice-backed, created on
first use; ONE instance = one store, in which a user's database `<db>` is named
`<userDID>/sql/<db>`, the resource its `sql/<db>` capability names; the public
principal has none) and operator-registered JDBC connections
(`adapters.sql.databases.<name>`, passwords as `s/` secret refs). Callers name a `db`, never a URL. Caps:
`sql/<db>` × `sql/query`|`sql/execute`. `sql/query` never changes data:
convex-db statements must parse as a single query, and other drivers run the
query in a read-only transaction that is always rolled back. PostgreSQL and
MySQL refuse writes in that transaction; for a driver that ignores read-only,
statements that commit on their own (DDL on some databases, non-transactional
tables) are not undone, so register such a database with a read-only database
user. The module ships its own `sql`
agent skill from its jar (materialises at `v/skills/data/sql` when the
module is loaded — the module-shipped-skill pattern, see `docs/SKILLS.md`).

Registered databases are shared: every signed-in user may query them and,
unless the entry sets `readOnly: true`, change them with `sql/execute`.
`readOnly` refuses `sql/execute` for every caller, the venue included, before a
connection opens; `sql/query` is unaffected. Venue-local databases have no such
flag. A registered name always means the registered database: a user's
venue-local database of that name is unreachable while the entry exists.

```json
{
  "adapters": {
    "sql": {
      "databases": {
        "reports": {
          "url": "jdbc:postgresql://db.internal/reports",
          "user": "covia",
          "password": "s/REPORTS_DB_PASSWORD",
          "readOnly": true
        }
      }
    }
  }
}
```

### SonnyLabs prompt scanning (covia-sonnylabs)

The optional **covia-sonnylabs** module exposes `v/ops/sonnylabs/scan`, a
thin fail-explicit adapter over SonnyLabs `POST /v1/scans`. It tests text for
prompt injection and returns the provider's structured findings and
allow/warn/flag/block decision unchanged. `capture` defaults to false; this
controls provider-side content retention, while the ordinary Covia Job still
records the operation input in the caller's job namespace.

```json
{
  "modules": ["modules/covia-sonnylabs-<version>-module.jar"],
  "adapters": {
    "sonnylabs": {
      "apiKey": "s/SONNY_LABS",
      "baseUrl": "https://api.sonnylabs.ai",
      "timeoutMillis": 30000
    }
  }
}
```

`apiKey` defaults to `s/SONNY_LABS` and is always an `s/NAME` reference, never
a literal credential. Store a SonnyLabs key with `scans:write` scope under the
name `SONNY_LABS` using `v/ops/secret/set` **as the venue identity**; `secret:set`
writes to its caller's store, so running it as an ordinary user will not
populate the venue-managed credential:

```text
grid_run operation=v/ops/secret/set input={"name":"SONNY_LABS","value":"<SonnyLabs key>"}
```

The configured reference is resolved only from the venue's secret store and
therefore provides an operator-managed shared key with `scans:write` scope.
A caller may instead store its own `SONNY_LABS` secret and pass
`apiKey: "s/SONNY_LABS"` to `scan`; that explicit
reference resolves only from the caller's own store. `baseUrl` supports the
SaaS default and operator-chosen self-hosted deployments, but is never a
caller input. Optional `apiVersion` pins the `Sonny-Api-Version` date header;
when absent the current stable v1 revision is used. Each scan receives a fresh
idempotency key unless the caller supplies `idempotencyKey` for a known retry.
Transport and non-2xx responses fail the Covia Job rather than fabricating an
allowed decision, leaving fail-open versus fail-closed policy to the workflow.

Loading the module does not automatically intercept prompts. Workflows call
the operation explicitly at the point where untrusted external text is about
to enter an LLM context or control an action. Agents can load the module's
skill at `v/skills/adapters/sonnylabs`; standard skilled agents discover it
after loading the root `discovery` skill. Pin that skill in `config.skills`
when scanning is a standing part of the agent's role. The skill contributes
only `v/ops/sonnylabs/scan` and teaches the inbound boundary, surface mapping,
decision handling, retention, secret reference and scanner-failure semantics.
The same asset is exposed in the adapter-owned catalog mirror at
`v/adapters/sonnylabs/skills/sonnylabs`.
The direct operation shape is, for example:

```text
grid_run operation=v/ops/sonnylabs/scan input={"text":"<untrusted text>","surface":"document"}
```

### Documents (covia-documents)

The optional **covia-documents** module reads PDF and Office documents as
text. Loaded, it adds `mode: "extract"` to `file:read`, `vault:read` and
`dlfs:read` — the document's readable text with pages or slides marked
(`--- page 3 ---`), a `pages` range (`"3-5"`), a `maxChars` cap reported as
`truncated` with the last page covered, and `meta` (title, author, created;
`scanned: true` with a note when a PDF has no usable text layer — there is no
OCR) — plus `v/ops/documents/extract` for bytes a caller already holds. It
ships PDFBox and POI, which is why it is a module rather than part of
`covia.jar`. Without it, `mode: "extract"` fails naming the module.

```json
{
  "modules": ["modules/covia-documents-<version>-module.jar"],
  "adapters": {
    "documents": { "maxChars": 16000 }
  }
}
```

- `documents.maxChars` — the character cap applied when a caller sets none
  (default `16000`; a caller may set its own up to 1,000,000).

Supported: `pdf`, `docx`, `xlsx`, `pptx`, legacy `doc`, `xls`, `ppt`, and plain
text formats (returned as themselves). The venue skill `v/skills/data/documents`
teaches agents to read documents in slices and to treat a scanned PDF as
unreadable rather than empty.

### Speech (covia-speech)

The optional **covia-speech** module turns audio into text and text into audio
through an OpenAI-compatible audio API: OpenAI by default, or any server that
speaks the same `/audio/transcriptions` and `/audio/speech` endpoints. Point it
at a local server on loopback, such as speaches or LocalAI, and no audio leaves
the venue's machine; a server that only transcribes keeps `transcribe` local but
cannot `speak`. The module can also do both inside the venue itself
([below](#local-transcription-and-speech-inside-the-venue)), and each direction
may use its own engine: what is said can be transcribed on this machine whatever
speaks.

```json
{
  "modules": ["modules/covia-speech-<version>-module.jar"],
  "adapters": {
    "speech": {
      "baseUrl": "https://api.openai.com/v1",
      "transcribeModel": "whisper-1",
      "speakModel": "tts-1",
      "voice": "alloy",
      "timeoutMillis": 120000
    }
  }
}
```

- `engine` — what transcribes: `openai` (default, the API at `baseUrl`) or `local`.
- `speakEngine` — what speaks: `openai` or `local`; by default the same as `engine`.
- `baseUrl` — the API root; HTTPS, or plain HTTP only on loopback. Never a caller input.
- `apiKey` — optional `s/NAME` reference to an operator-held key, resolved from the
  venue's own store and used for every caller. Without it each caller's own
  `s/<keyName>` is used when it exists, and no key at all when it does not, which
  a local server accepts.
- `keyName` — the caller secret name used then (default `OPENAI_API_KEY`, the
  name the `langchain` operations use).
- `transcribeModel`, `speakModel`, `voice` — defaults a caller may override per call.

Operations:

- `v/ops/speech/transcribe {ref, mediaType?, language?, prompt?, model?}` reads
  audio at a reference with the caller's own authority (at most 20 MiB) and
  returns `{text, language?, seconds?, model, engine, ms}`. Silence returns no
  `text`. A caller that already holds the audio, such as an app recording a
  microphone, gives it as base64 `bytes` with its `mediaType` instead of a
  `ref`, and it is stored nowhere. Raw PCM is `mediaType: "audio/L16"` (16-bit little-endian mono, 16 kHz
  unless `sampleRate` or a `rate=` parameter says otherwise) and travels as WAV.
  Anything that is not audio returns `{}`, so the operation is a ready-made
  `mediaOperation` for Telegram and WhatsApp agent bindings: a voice note's
  transcript becomes its attachment's `text`.
- `v/ops/speech/speak {text, voice?, model?, format?, speed?, instructions?,
  language?, destination?, fileName?}` synthesises up to 4,096 characters and
  stores the audio without overwriting anything, by default as Ogg/Opus (a voice
  note; WAV from the local engine) in the caller's private DLFS `speech` drive; a
  `destination` directory is written with the caller's authority. It returns
  `{ref, mediaType, size, fileName, format, voice, model, engine}`; Telegram's
  `sendVoice` takes an Ogg/Opus ref.
- `v/ops/speech/say {text, voice?, model?, format?, speed?, instructions?,
  language?}` synthesises the same way and returns the audio inline as base64
  `{bytes, size, mediaType, format, voice, model, engine}`, for an app that plays
  it at once. It is a read: nothing is stored, and run as a result (not invoked
  as a tracked Job) it leaves no job record of the words or the audio.
- `v/ops/speech/engines {}` lists the engines, the one that transcribes first
  and then the one that speaks when it is another: whether each is local,
  `transcribes` and `speaks`, its models and default voice, and whether a key
  resolves for the caller, without endpoints or keys.
- `v/ops/speech/prepare {for?}` gets an engine ready before any audio or text is
  in hand, for an app that asks its owner first: the local engine fetches the
  model to transcribe with (or, with `for: "speak"`, to speak with) and its
  libraries, which can take minutes while `engines` shows the progress. It
  returns what `engines` does; a remote engine needs nothing.
- `v/ops/speech/listen {sampleRate?}` and `v/ops/speech/hear {id, bytes?, end?}`
  are live dictation, on the local engine only, for an app that shows the words
  while someone is still speaking. `listen` opens one and returns its `id`;
  each `hear` gives it more raw PCM (half a second or so) and returns
  `{settled, partial, text, quiet?}`: the words up to the last pause, decoded
  once and kept, then those still being spoken, decoded again as they grow,
  and the seconds since speech was last heard, for an app that ends on a long
  pause. With `end` the rest settles, a short last word such as a lone "go"
  heard together with the stretch before it, and the dictation closes. It
  belongs to the principal that opened it: only a request with that
  principal's authority feeds it, its access tokens included, but not its
  agents or another user. One left unfed for two minutes is dropped, and
  nothing is stored.

A transcript lives in the operation's Job like any other result. Provider
failures fail the Job; nothing is retried.

#### Local transcription and speech inside the venue

`"engine": "local"` transcribes, and `"speakEngine": "local"` speaks, inside the
venue's own JVM with sherpa-onnx, so neither audio nor text leaves the machine
and no server is needed. With `engine: "local"` alone the local engine does
both; set `speakEngine: "openai"` to keep transcription here and have a provider
speak, or `engine: "openai"` with `speakEngine: "local"` for the other way about.
It runs on glibc Linux (x64, arm64), macOS (Apple Silicon, Intel) and Windows
x64; not on musl systems such as the Alpine Docker image, where `engines` says
so.

```json
{
  "adapters": {
    "speech": {
      "engine": "local",
      "local": {
        "transcribeModel": "parakeet-tdt-v3",
        "speakModel": "vits-ljs",
        "voice": "0",
        "nativePath": "/opt/covia/speech-natives",
        "prefetch": true
      }
    }
  }
}
```

- `transcribeModel` — `parakeet-tdt-v3` (default; 25 European languages, about
  670 MB), `parakeet-tdt-v2` (English), `moonshine-base` or `moonshine-tiny`
  (English, smaller). The venue fetches the model once, file by file at a pinned
  revision and SHA-256, the first time it is needed (or at start with
  `prefetch: true`); `engines` shows the progress. Only the configured model runs.
- `speakModel` — the voice. Neither needs espeak-ng data, so nothing is unpacked
  and nothing under the GPL is loaded. Fetched the same way, when first needed or
  on `prepare {for: "speak"}`; `engines` shows it as `voiceModel` and `voiceState`.
  - `vits-ljs` (default; English, one voice, about 115 MB, Apache-2.0). It says
    the words of its lexicon, and sherpa-onnx would drop any other without a
    sound, so the venue first makes the text sayable: numbers, currency and
    common symbols become words and accents fold; a Latin word the lexicon lacks
    is spelled letter by letter and named in the result's `spelled`; anything
    else fails the request, naming it. Nothing is passed over quietly.
  - `supertonic-3` (31 languages, several voices, about 145 MB). It reads text
    as characters, so it says any word, faster and better than `vits-ljs`; its
    model is OpenRAIL-M, an open licence with use-based restrictions that pass
    to anyone using it.
- `voice` — the default voice, a number from 0; a caller may name another per
  call. A caller's `language` (default `en`) tells `supertonic-3` what language
  the text is in; `vits-ljs` speaks English only.
- `nativePath` — a directory holding sherpa-onnx 1.13.8's native libraries for the
  platform (`onnxruntime` and `sherpa-onnx-jni`), installed by the operator or
  embedder; signed copies are fine. Alternatively `fetchNatives: true` lets the
  venue download sherpa-onnx's own build for the platform, pinned by SHA-256. A venue
  fetches no native code unless told to.
- `cacheDir` — where models and fetched libraries live; by default `cache/speech`
  beside a persistent store, otherwise `~/.covia/cache/speech`.
- `threads` — decoding threads, 1–16 (default half the cores, 2–4).

Run the venue with `--enable-native-access=ALL-UNNAMED` (as for the Python
module); without it Java 24 and later print a warning when the libraries load,
and `engines` reports `nativeAccess: false`. A note longer than 30 seconds is
split on its pauses; notes over 10 minutes are refused. WAV, raw PCM and Ogg/Opus
voice notes are read; other formats are refused. The model is loaded when first
used, takes about 1 GB of memory outside the Java heap, decodes one note at a
time, and is released after 5 minutes unused. The voice speaks 16-bit mono WAV
at its own rate (22.05 kHz for `vits-ljs`, 44.1 kHz for `supertonic-3`) and nothing else, so `speak` and `say` default to
`wav` here and refuse other formats; it is loaded and released the same way, and
shares the one native thread with transcription, so one waits for the other.

Credits: sherpa-onnx (Apache-2.0; its Java API is vendored in the module with its
licence), ONNX Runtime (MIT), Silero VAD (MIT), Concentus (BSD), Parakeet TDT
(CC-BY-4.0, NVIDIA), Moonshine (MIT, Useful Sensors), VITS LJSpeech (Apache-2.0
as published for sherpa-onnx; VITS is MIT, LJSpeech public domain, its lexicon
from the CMU Pronouncing Dictionary, BSD), Supertonic (model
OpenRAIL-M, Supertone: open use with use-based restrictions that pass to anyone
using it). The models are fetched by the venue from Hugging Face, not
distributed with Covia.

### Who a chat message comes from

Telegram, Discord, WhatsApp and Slack bindings share one rule: every message
comes from a principal, and the binding identifies which.

- **A sender the binding's `allow` names** comes from the binding's
  principal: its `user` for an operator-declared binding; for one made with
  `<provider>:create`, its creator — an agent as itself, bounded by its
  current `config.caps`, never its owner.
- **A sender only `open: true` admits** is anonymous: the venue's public
  principal, under `auth.public.caps`. They may ask only an agent whose
  `accepts` is `"anyone"`. The configured handler is a bound call, so it
  checks its action authority without requiring `invoke` on the handler.
  With public access off, they are not served.
- **The authentication record** travels with the request: the binding, the
  provider-scoped identity it authenticated, how delivery was verified, and
  the channel in one shape for every provider — `sender {id, handle?, name?}`,
  `chat {id, kind}`, `thread`, `space`, `message`, with provider extras under
  the provider's name ([AUTH.md §5.3](AUTH.md#53-channel-methods-messaging-bindings)).
  A binding's media and reply operations receive it. The agent records the
  binding as where the turn started, with the sender's and chat's ids, beside
  the turn and never in the message, so nothing typed can pose as it, and an
  LLM agent's context shows it as a `[From …]` element before every message
  from anyone but the owner, and before the owner's whenever where it comes
  from changes (AGENT_CONTEXT.md §1.2). The message itself is the sender's text,
  or `{text, attachments, content?}` when it carries media.
- **The agent acts as itself**, whoever asked: its tool calls under its own
  `config.caps`, its harness with its controller's authority (UCAN.md §5.4).
  The binding's work for it — `mediaOperation`, `replyOperation` — runs as
  the agent when the binding's principal is the agent or its owner, and
  otherwise as the binding's principal. Storing a message's media is the
  binding's own work: it runs as the binding's user, narrowed to writing the
  media drive named for the adapter, so the agent needs no grant on it.

A `user: "public"` binding's allow-listed senders are the public principal
too, so they are bound by the public scope. A capped agent's own binding asks
it as the agent, so the agent's `caps` need `agent/message` on itself.
The bound chat call needs no additional `invoke` grant.

### Telegram bots (covia-telegram)

The **covia-telegram** module (`telegram` adapter) runs operator-declared
Telegram bots that connect chats to the venue, and gives agents a way to
message people on Telegram. Bots live in the adapter's *effective*
configuration, so they follow the runtime adapter lifecycle: a
`v/ops/venue/adapter/configure` call adds, removes or changes bots on a
running venue (only changed bots restart), and the venue config is
authoritative again after a restart.

```json
{
  "modules": ["modules/covia-telegram-<version>-module.jar"],
  "adapters": {
    "telegram": {
      "bots": {
        "assistant": {
          "token": "s/TELEGRAM_BOT_TOKEN",
          "user": "did:key:z6Mk...",
          "agent": "Assistant",
          "allow": [123456789, "@mike"],
          "parseMode": "Markdown",
          "greeting": "Hi — I'm the venue assistant."
        },
        "orders": {
          "token": "s/ORDERS_BOT_TOKEN",
          "user": "did:key:z6Mk...",
          "operation": "o/telegram-to-orders-db",
          "reply": "Recorded, thanks.",
          "allow": ["@warehouse_lead"]
        }
      },
      "apiUrl": "https://api.telegram.org/bot"
    }
  }
}
```

Per bot:

- `token` — the token from @BotFather, as an `s/NAME` secret reference
  (resolved in the bot user's store, then the venue's; a literal is accepted
  but never logged or listed). Only operator-declared bots fall back to the
  venue's store: a bot created with `telegram:create` resolves secrets with
  its creator's authority, so a bot an agent created uses its user's secret
  only under `secret/use` in that agent's caps, and another principal's only
  under a `secret/use` grant. A bot
  whose secret is absent parks as `PENDING` and retries (once after 2 s, then every 30 s), so provisioning the secret later brings it
  up without a restart.
- `user` — the principal the bot's allow-listed senders come from
  ([Who a chat message comes from](#who-a-chat-message-comes-from)), with its
  full authority, so it should be the owner of the agent it routes to: a DID,
  or `u:<name>` for a user of this venue
  ([AUTHORITY.md](AUTHORITY.md#where-names-resolve)), expanded when the bot
  starts, where one naming no principal here is a configuration error.
  `"public"` names the venue's public principal (the same identity as an
  anonymous MCP client on a public venue), which is what a local dev venue's
  agents are owned by.
- `agent` **or** `operation` — the **inbound handler**. `agent` is an agent
  reference ([AGENT_LOOP.md §1.1](AGENT_LOOP.md#11-agent-references)); a bare
  id or `g/<id>` names an agent of the bot's `user`, and a reference that names
  no agent is refused when the bot is created. This holds for every messaging
  provider's bindings. With `agent`, each
  Telegram chat (or forum topic) is one `agent:chat` session, persisted at
  `:adapters/telegram/config/<bot>/sessions/<chatId>` so
  conversations survive restarts; `/new` starts a fresh one. The agent
  receives each turn as the sender's text, from the principal the bot
  authenticated, with the Telegram sender, chat and topic in the
  authentication record ([Who a chat message comes from](#who-a-chat-message-comes-from)),
  so it knows who is on the other end without trusting anything typed. The
  module ships an agent template for exactly this role,
  `v/agents/templates/telegram` (phone-chat register, the From element, per-chat
  sessions, memory pinned into context, telegram/venue/covia skills;
  provider composed at create time): `agent:create {agentId, config:
  ["v/agents/templates/telegram", {llmOperation, model}]}`. With
  `operation`, every update invokes that reference with the **Telegram
  `Update` exactly as sent** — snake_case, `message` / `edited_message` /
  `callback_query` / … nested as Telegram nests them (a photo arrives as
  `message.photo[]` with `file_id`s and `message.caption`; a button tap as
  `callback_query.data`) — plus `bot`. The module never reshapes messages:
  for a target whose input is not an Update — a deterministic SQL write, a
  webhook, a log to some location — point `operation` at a small **mapping
  operation you own** (an orchestration, a pinned op…) that takes the Update
  and does the work. Agent bots also download photos, voice/audio, documents,
  video/video notes, animations and stickers into the owner's DLFS `telegram`
  drive after admission, as the bot's own work, which writes only that drive
  (the agent needs no grant on it). Each turn retains its caption and `attachments`
  descriptors (`kind`, `file_id`, `ref`, `mediaType`, provider metadata).
  Images reach the LLM as asset-reference image blocks; the agent needs
  `crud/read` on the referenced DLFS files and a vision-capable model.
  Other media remains available by protected reference. No speech provider,
  document extraction or video understanding is enabled implicitly; with the
  speech module loaded, `mediaOperation: "v/ops/speech/transcribe"` transcribes
  voice notes and passes everything else through.
  Operation bots retain the SDK-decoded Telegram update shape and can call
  `telegram/download` explicitly. Telegram update fields unknown to the SDK
  may be absent. Jobs remain the execution record; a private inbox records
  durable intake and delivery state.
- `reply` — for an `operation` handler: `true` (default: the result
  rendered as text — a string as-is, a map's
  `text`/`response`/`content`/`message`/`result`, else pretty JSON),
  `false` (never reply), or a fixed acknowledgement string; a result with
  no text sends nothing. Agent conversations reply with the agent's answer,
  and send nothing when it ended its turn without one. Handler failures are
  always reported to the
  sender.
- `allow` — Telegram user ids and/or `@usernames` permitted to talk to the
  bot. **Fail-closed**: with no `allow` and no `open: true`, everyone is
  refused (in private chats they are told their user id, so an operator can
  add it). `open: true` also admits everyone else, as anonymous senders —
  appropriate only for a bot whose target is safe for the public.
- `parseMode` — `Markdown`, `MarkdownV2` or `HTML` for replies; omit for
  plain text. Markup Telegram rejects is resent as plain text. None of the
  three renders an agent's Markdown as written; for an agent bot use
  `replyOperation: "v/ops/telegram/format"`, whose `HTML` the reply then uses.
- `greeting` — the `/start` reply (default names the agent and venue).
- `mediaOperation` — optional, agent bots only. Runs once per downloaded
  attachment, as the bot's work for its agent. Input is the attachment descriptor plus
  `caption` (empty when absent) and `authentication`, the message's
  authentication record (bot, sender, chat, topic and reply IDs).
  Return an object: `{}` leaves this attachment untouched; optional non-empty
  `text` supplies a transcription/extraction. The full non-empty result is
  retained under `attachment.result`, so application record IDs, language and
  other structured output survive. Output cannot overwrite the original
  `ref`, media type or Telegram metadata. Use an application operation to
  select handling by `kind` or `mediaType`; a speech-only handler can return
  `{}` for photos and documents. Malformed results and processing failures
  fail the turn visibly rather than silently dropping the attachment.
- `replyOperation` — optional, agent bots only. Takes `{response, authentication}` after
  the agent completes and returns a non-empty string or `{text: "..."}`,
  optionally with `parse_mode`, which then wins over `parseMode`.
  This is the application's place to render structured responses or remove
  internal UI notation for Telegram. The stored agent response is unchanged.
  Formatting failure reports an error; it never sends the raw response as a
  fallback. Normal Telegram text splitting, formatting and topic replies
  still apply afterwards. `v/ops/telegram/format` is the stock formatter:
  it turns the agent's Markdown into Telegram HTML (headings as bold lines,
  lists as bullet lines, tables as a monospaced block, raw HTML shown as
  text) and returns `parse_mode: "HTML"`, so naming it is the whole setup.
  An application with its own hook calls it after its own processing and
  returns its text and `parse_mode`.

Both hooks invoke ordinary Covia operation references as the bot's work for
its agent ([Who a chat message comes from](#who-a-chat-message-comes-from)),
with normal Jobs, secret resolution and capability checks, and no turn timeout.
They may be application adapters, orchestrations or other operations; Telegram
has no built-in speech provider or application-specific reply syntax. Runtime
`telegram/create` persists both references and restores them on restart.
For complete control of intake, routing and outbound media/buttons, configure
an `operation` handler instead of `agent`; it receives provider-shaped updates
and can use the same `telegram/download`, `send` and `call` operations.

`apiUrl` overrides the Bot API base (a proxy, or a test double); it defaults
to Telegram's. Built-in commands: `/start`, `/help`, `/new`, `/id`. Messages
are answered in order per chat, with a typing indicator while the agent
works; long replies are split at Telegram's 4096-character limit. Polling is
long-poll (`getUpdates`); no inbound port or webhook is required. Disabling
the adapter (`adapters.telegram.enabled: false` or `adapter/disable`) stops
its bots without confirming updates; enabling it starts them again, with any
configuration given meanwhile, and Telegram redelivers the backlog.

Bots can also be **created at runtime by their user**: `v/ops/telegram/create
{name, token: "s/…", agent | operation, reply?, allow?, open?, parseMode?,
greeting?, mediaOperation?, replyOperation?}` makes a bot whose allow-listed senders come from the caller — an agent as itself (no `user` — a user cannot
create a bot acting as someone else; the token must be a secret reference),
records it at
`:adapters/telegram/users/<caller-did>/bots/<name>`, starts it,
and re-arms it on every venue start or module load; `v/ops/telegram/delete
{name}` stops and removes it (record and sessions). Both are gated on
`<caller>/telegram/<name>` × `telegram/manage`. Config-declared bots stay
the operator's (delete refuses them); `telegram:bots` reports `managed:
config | runtime`. Bot names are per user for created bots; `send`/`call`
resolve `bot` against the caller's own bots first, then config bots.
The adapter owns this private schema; user association does not grant direct
workspace access. User-managed content stays wherever the user chooses (for
example `w/memory`), and bot tokens remain `s/` references. The adapter's
global state root is fixed and is not a configurable `statePath`. Upgrades
migrate pre-0.9 Telegram records from `w/telegram/bots` as they are found.

Operations — all in Telegram's own field names, so the Bot API reference is
the reference: `v/ops/telegram/send {bot?, chat_id, text, parse_mode?,
reply_parameters?, reply_markup?, …}` (the `sendMessage` parameters as-is;
returns the sent `Message`; text over 4096 characters is split and rejected
markup is resent plain) — gated on `<bot user>/telegram/<bot>` ×
`telegram/send`, so the bot's user and their agents (within scope) may send
and anyone else needs a delegation from that user; `v/ops/telegram/call
{bot?, method, params}` — any other Bot API method with its documented
parameters (`sendPhoto`/`sendDocument` by `file_id` or URL, `editMessageText`,
`deleteMessage`, `answerCallbackQuery`, `getChat`, …; `getUpdates`,
`setWebhook`, `deleteWebhook`, `logOut`, `close` are refused as the venue's
own update loop owns them) — gated on `telegram/call`;
`v/ops/telegram/bots` — the caller's bots
with state (`STARTING`, `PENDING`, `RUNNING`, `STOPPED`), Telegram username,
last error and counters, tokens never included; and `v/ops/telegram/format
{markdown}` — Markdown to Telegram HTML with `parse_mode: "HTML"`, read-only
and ungated, as it touches no bot. Refused HTML is resent as the plain text
it shows, never as its markup. The module ships a lightweight
`telegram` agent skill (`v/skills/adapters/telegram`) for ordinary messaging
and status. It reveals `telegram-bot-management` only when an agent needs to
create, repair or delete a user-owned bot; that child in turn reveals the
encrypted-secret skill used to store BotFather tokens.

Telegram transfer operations:

- `telegram/download {bot?, file_id, destination?, fileName?}` returns
  `{file_id, ref, fileName, size}`, plus `file_name` (original name) and
  `contentType` when known. `destination` is a directory reference, e.g.
  `dlfs/imports` or `file://inbox`, with an optional trailing slash. Omit it
  for the bot owner's DLFS `telegram` drive. Explicit directories use the
  caller's authority through `Engine.createContent`; DLFS and configured
  file roots support this, as can other providers implementing create-only
  writes. Parent directories must exist. Readable asset/HTTP references are
  not automatically writable destinations.
  Optional `fileName` is a safe basename (at most 200 UTF-8 bytes), not a path.
  Otherwise the adapter prefers a safe original filename retained from an
  admitted message, then a generated name. Conflicts receive a numeric suffix
  before the extension: `report(1).pdf`, `report(2).pdf`, etc. Existing files
  are never replaced, including concurrent downloads. The returned `fileName`
  is the actual stored spelling; DID URL references encode spaces and Unicode.
  Telegram's [`getFile`](https://core.telegram.org/bots/api#getfile) may lose
  the original filename and MIME type, so both are retained in private bot
  state from admitted messages and survive restarts. A previously unseen
  `file_id` needs an explicit `fileName` to preserve a name known to the caller.
  Runtime bot deletion removes this metadata along with its receipts, while
  downloaded files remain. Requires `telegram/call` on the bot; reading the
  result remains separately authorized by its provider. Token-bearing download
  URLs are never returned.
- `telegram/call` accepts `files: {partName: {ref, filename?}}`. References
  resolve under the caller's authority. For `sendVoice`, use `files.voice`
  and omit `params.voice`; for albums use `attach://partName` in
  `params.media`. Up to ten parts and 20 MiB total upload bytes are allowed.
  Downloads are bounded to 20 MiB, including streaming bodies with no size.
  HTTP redirects and automatic transport retries are disabled.

Accepted updates are flushed through `WebhookInbox` before advancing the poll
acknowledgement. Pending receipts resume in update order at startup/re-enable;
completed receipts deduplicate redelivery and are retained for seven days.
Receipts are private and scoped to the Covia owner and Telegram bot account.
For local agent routes, delivery is one native lattice transaction: append the
input to the session, save the chat-to-session mapping, and complete the receipt
with its session and Job IDs. The venue flushes before waking the agent. A
receipt therefore means **input delivered**, independently of turn completion,
reply formatting or Telegram sending. Later inputs can enter the same session
while the agent is working. Duplicate admission rolls back its entire draft;
queued input survives a restart before wake and is processed by agent recovery.

`telegram:bots` reports `pendingUpdates`, `startedUpdates` and `failedUpdates`.
Workers claim a receipt as STARTED before media download or preprocessing.
Each message gets one attempt. A known admission failure becomes FAILED with
`reason` and `lastError`; the sender receives one "not delivered" notice. FAILED
receipts are never retried or reported again, including after restart. A failed
flush propagates directly and does not undo already committed admission.
Interrupted STARTED work remains for inspection; it is not replayed automatically.
A suspended agent is checked before dispatch, so it gets no failed chat Job.
Commands, operation handlers and remote agent facades retain the
STARTED/COMPLETE protocol: STARTED includes in-flight and uncertain interrupted
work and is not replayed automatically. Old STARTED receipts also remain for
inspection. Completed receipts are retained for seven days, so deduplication is
bounded by that retention window.

Outbound replies are separate best-effort continuations. A formatting or send
failure is reported without reopening the inbound receipt. Reply continuations
are not a durable outbox: a process interruption can lose an unsent reply, and
uncertain sends still need reconciliation. Removing a runtime bot removes its
receipts, but downloaded files remain in its owner's DLFS drive.
Store durability follows the venue configuration (temporary venues remain
ephemeral). Media albums retain `media_group_id` but each message is a separate
turn; `/new` resets only the current topic. The authentication record carries
the topic as its `thread`, and the reply-to and media-group IDs under
`telegram`, when Telegram supplies them.

### Discord bots (covia-discord)

The optional **covia-discord** module connects Discord bots over the Gateway
and exposes Discord REST operations. It follows the same identity, Job,
capability, persistence, and runtime lifecycle model as `covia-telegram`, but
uses Discord channel snowflakes and Discord's 2000-character message limit.

```json
{
  "modules": ["modules/covia-discord-<version>-module.jar"],
  "adapters": {
    "discord": {
      "bots": {
        "assistant": {
          "token": "s/DISCORD_BOT_TOKEN",
          "user": "did:key:z6Mk...",
          "agent": "Assistant",
          "allow": ["123456789012345678", "@mike"],
          "mentionOnly": true,
          "greeting": "Hi — I'm the venue assistant."
        }
      },
      "apiUrl": "https://discord.com/api/v10"
    }
  }
}
```

Create the application and bot in the Discord Developer Portal, enable the
**Message Content Intent**, invite it with permissions to view channels, read
message history, and send messages, then store its token as a venue/user
secret. The module accepts the token bare or as `Bot <token>`. The venue's
Discord connection skill sends the secret whole as its `Authorization` header
and so needs `Bot <token>`; stored that way, one secret serves both. `MESSAGE_CONTENT` is required for ordinary guild message content;
DMs and direct mentions alone are not a substitute for enabling it when the
bot is expected to process guild text.

Each bot has exactly one `agent` or `operation` handler. Agent conversations
persist under `:adapters/discord/config/<bot>/sessions/<channelId>`
and receive the sender's text, or `{text, attachments}` when the message
carries files; the authentication record holds the Discord sender, channel and
server. Operation handlers receive a normalized Discord
message record including attachment ids, filenames, URLs, sizes and types.
Each inbound turn is a Job of the principal it comes from
([Who a chat message comes from](#who-a-chat-message-comes-from)). `allow`
accepts Discord user snowflakes or usernames and fails closed unless
`open: true`.
DMs are handled directly; guild messages require a bot mention by default.
Set `mentionOnly: false` only when the bot should process every allowed
message it can see. Built-in text commands are `!start`, `!help`, `!new`, and
`!id` (slash-shaped `/...` text is also recognized; these are not registered
Discord application commands).

`v/ops/discord/send {bot?, channel_id, content, reply_to?,
suppress_embeds?, allowed_mentions?, embeds?, components?}` sends messages,
splitting long content, and requires `<owner>/discord/<bot>` ×
`discord/send`. `v/ops/discord/call {bot?, method, route, body?}` calls a
relative Discord API v10 REST route and requires `discord/call`; Gateway,
OAuth, absolute, and traversal routes are refused. HTTP 429 responses honor
Discord's `retry_after` once. `discord:bots` reports state/counters without
tokens. Runtime `discord:create` requires an `s/NAME` token reference and
persists at
`:adapters/discord/users/<caller-did>/bots/<name>`;
`discord:delete` removes it and its sessions. The adapter owns this private,
fixed schema; tokens remain in `s/`, and user-managed content is not moved
into it. These require `discord/manage`. The module also publishes
`v/skills/adapters/discord` and `v/agents/templates/discord`.

### WhatsApp and Slack text messaging

The optional **covia-whatsapp** and **covia-slack** modules use signed HTTP
callbacks at `/webhooks/<adapter>/<binding>`, with shared durable intake,
ownership gates and conversation sessions. Slack can instead receive events
over Socket Mode, which needs no public URL. Both publish `send`, `create`,
`delete` and `bots` operations and module-owned agent skills; WhatsApp also
publishes `download`, which saves a received message's media by its media id.

- [WhatsApp setup](../../covia-whatsapp/README.md): Cloud API phone-number
  bindings, Meta verification/signatures, numeric sender admission and text replies.
- [Slack setup](../../covia-slack/README.md): workspace-installed apps, signed
  Events API or Socket Mode DMs/channel mentions, separate sender/channel
  admission and threads.

Configure `adapters.<provider>.bots` with an owner and exactly one `agent` or
`operation`. All credentials must be `s/NAME` references. `apiUrl` is an
operator-only endpoint override (HTTPS, or HTTP on loopback for testing),
never an operation parameter or public setting. `bots` returns the exact
callback path, or the connection state for a Socket Mode binding; config
bindings use `c-<name>`, runtime bindings an opaque owner-specific name. Runtime creation infers the owner from the caller and
requires `<provider>/manage`; sends require `<provider>/send` on the binding,
and WhatsApp downloads `whatsapp/download`. `bots` lists each binding the
request may manage (`<provider>/manage` on `<owner>/<provider>/<name>`), by
its own authority, its agent's or token's caps or a grant it presents, and
every binding to the venue.

Senders are identified as in
[Who a chat message comes from](#who-a-chat-message-comes-from). Both fail
closed on empty admission lists, acknowledge only after durable
acceptance and perform Jobs/replies asynchronously. Pending receipts resume;
started receipts require inspection after an interruption and are never
blindly replayed. Local agent input, receipt and session mapping commit together;
COMPLETE means delivered, not replied. Handoffs are attempted once. Missing,
suspended, terminated or refusing agents fail without a chat Job. Failed or
reconfigured receipts become FAILED and remain in the `failed` count.
Storage failures are reported directly without background retries.
The linked guides describe configuration changes, retention
and supported provider features. These modules do not install OAuth flows or
WhatsApp templates; Slack handles no media.

### Claude Code (covia-claude-code)

The **covia-claude-code** module (`claudecode` adapter) lets agents and jobs
drive the [Claude Code](https://claude.com/claude-code) CLI in
operator-authorised directories. It runs the `claude` executable of the
venue's own OS user, so it authenticates exactly as that user's `claude`
does — a Claude subscription login (Max/Pro), a `claude setup-token`
long-lived token, or an API key. Executing a coding agent on the host is a
serious capability, so the module is opt-in (not in `covia.jar`) and every
run is pinned to a **project**: a directory the operator has named.

```json
{
  "modules": ["modules/covia-claude-code-<version>-module.jar"],
  "adapters": {
    "claudecode": {
      "command": "claude",
      "env": { "CLAUDE_CODE_OAUTH_TOKEN": "s/CLAUDE_CODE_OAUTH_TOKEN" },
      "maxSessions": 4,
      "idleSeconds": 900,
      "defaults": { "model": "sonnet", "permissionMode": "acceptEdits", "maxTurns": 40 },
      "projects": {
        "covia": {
          "path": "/srv/projects/covia",
          "user": "did:key:z6Mk...",
          "description": "The Covia monorepo",
          "options": { "allowedTools": ["Read", "Edit", "Bash(git *)", "Bash(mvn *)"] }
        },
        "docs": { "path": "/srv/projects/docs", "user": "public" }
      }
    }
  }
}
```

Adapter settings:

- `command` — the `claude` executable (a string) or a full argv array
  (default `"claude"`). The module always appends the headless
  stream-json flags; a run's options add the rest.
- `env` — environment for every `claude` process, values may be `s/NAME`
  secret references (resolved in the venue store). This is where a headless
  venue provides `CLAUDE_CODE_OAUTH_TOKEN` (from `claude setup-token`) or an
  `ANTHROPIC_API_KEY`. On a machine with an interactive `claude` login,
  nothing is needed — the subscription login is used. `ANTHROPIC_API_KEY`
  takes precedence over a subscription login, so set it only when API
  billing is intended. `COVIA_VENUE_DID` and `COVIA_PROJECT` are always
  exported.
- `defaults` — Claude Code options applied to every run (a project and then
  the call override them); see the option list below.
- `maxSessions` — the cap on live `claude` processes (each ≈400 MB). When a
  new session needs a slot and the cap is reached, the least-recently-used
  idle process is stopped; if all are busy, the new run waits. Default `4`.
- `idleSeconds` — a warm process with no activity for this long is stopped
  (its session stays resumable). `0` keeps processes until explicitly
  stopped. Default `900`.

Per project:

- `path` — an existing directory; Claude Code's working directory. A caller
  never chooses a directory, only a project name.
- `user` — the principal that owns the project, a DID or `u:<name>` for a
  user of this venue ([AUTHORITY.md](AUTHORITY.md#where-names-resolve)),
  expanded when it is used, where one naming no principal here is a
  configuration error: that user and their agents may run
  in it (`<owner>/claudecode/<project>` × `claudecode/run`), anyone else
  needs a delegation from them. `"public"` names the venue's public
  principal (a local dev venue's default identity); `"venue"` (the default)
  the venue identity itself.
- `description`, `options` — a human/agent-facing description and
  project-level Claude Code options overlaying the adapter defaults.

Sessions and processes are distinct. A **session** is a Claude Code
conversation; Claude Code writes every turn to its own transcript on disk,
so a session outlives its process and is continued with `--resume`. A
**process** is a warm cache kept between turns (unless a run sets
`keepAlive: false`), reaped by the pool, and respawned transparently on the
session's next turn — so a caller only ever sees a slightly slower reply,
never lost context, even across a venue restart.

A session belongs to the project it runs in, and resumes only there: once
Claude Code has run a session, a call naming another project is refused and
the session is left as it is. A resume that never runs (Claude Code does not
find the session, or the call is cancelled first) claims nothing. Before the
venue has seen a session, after a restart, only Claude Code keeps projects
apart, and it does so by directory: two projects on one path share sessions.

Operations:

- `v/ops/claudecode/run {project?, prompt, session?, …options}` — one turn
  as one Job. Completes with `{result, structured?, session, project,
  subtype, isError, turns, costUsd, durationMs, model, permissionDenials}`.
  Pass `session` (from a previous result) to continue that conversation.
  While it runs, the job's progress is its latest step, with `{toolCalls,
  lastTool, text, session, model}` as detail. A turn Claude Code reports as an error (`error_max_turns`,
  `error_max_budget_usd`, `error_during_execution`) **fails** the Job with
  the reason and the session id to resume. `project` may be omitted when the
  caller can use exactly one project or `session` names a known one.
- `v/ops/claudecode/session {project?, prompt?, session?, …options}` — a
  long-lived conversation as one Job (for clients that hold a job handle:
  REST/SSE, A2A). It runs the optional first `prompt`, then waits in
  `INPUT_REQUIRED` with the latest reply as its output; each message posted
  to the job (`{content}` / `{prompt}`) is the next turn, `{end: true}`
  finishes it. Restored after a restart, it resumes from the session id on
  its job record, as the principal that started it with the authority that
  principal holds then: the grants it presented are kept on the job until
  the job ends. It keeps the options its call asked for, as the job's input
  records them; a `bypassPermissions` mode the project no longer allows ends
  the job. Every turn checks again that the caller may run in the
  project; a turn it may not is refused to the sender, and the session
  waits.
- `v/ops/claudecode/sessions {project?}` — the sessions this venue knows in
  projects the caller may use (live and recently stopped; all resumable).
- `v/ops/claudecode/stop {session}` — stop a session's live process (the
  conversation is kept on disk).
- `v/ops/claudecode/projects` — the projects the caller may run in.
- `v/ops/claudecode/create {name, path, user?, description?, options?}` /
  `v/ops/claudecode/delete {name}` — the runtime project registry. Both need
  **venue authority** for `claudecode/manage` on
  `<venueDID>/claudecode/projects`
  ([VENUE_AUTHORITY.md](./VENUE_AUTHORITY.md#how-it-works-today)), because naming a
  directory the venue's OS user may execute code in is an operator decision.
  Runtime projects are recorded at `w/claudecode/projects/<name>` in the
  venue workspace and re-armed at every start; config-declared projects are
  the operator's (create/delete refuse them).

Per-call / project / default options (all optional): `model`,
`fallbackModel`, `effort`, `permissionMode` (`default` denies anything that
would prompt — there is nobody to answer in a headless run; `acceptEdits`,
`plan`, …; `bypassPermissions` is only allowed in a project configured with
it), `allowedTools`, `disallowedTools`, `tools`, `maxTurns`, `maxBudgetUsd`,
`appendSystemPrompt`, `systemPrompt`, `jsonSchema` (→ validated `structured`
output), `agent`, `keepAlive`. **Operator-only** options (a project or the
adapter, never a call): `addDirs`, `mcpConfig`, `strictMcpConfig`,
`settings`, `env`. The module ships a `claudecode` agent skill
(`v/skills/adapters/claudecode`). Jobs have no framework timeout — a Claude Code run
may take many minutes; clients poll and reconnect by job id.

### Kubernetes (covia-kubernetes)

The **covia-kubernetes** module (`kubernetes` adapter) lets agents inspect and
manage workloads on Kubernetes clusters the operator declares. It uses the
official Kubernetes Java client, so a cluster is reached as `kubectl` reaches
it: through a kubeconfig file (certificates, tokens, or exec credential
plugins such as `gke-gcloud-auth-plugin`), or, for a venue running in a pod,
through the pod's own service account. Its design is in
[adapters/KUBERNETES.md](adapters/KUBERNETES.md).

```json
{
  "modules": ["modules/covia-kubernetes-<version>-module.jar"],
  "adapters": {
    "kubernetes": {
      "clusters": {
        "dev": {
          "kubeconfig": "/etc/covia/kubeconfig",
          "context": "gke_covia_dev",
          "user": "venue",
          "namespaces": ["covia-test"],
          "description": "Dev cluster for hosted venues"
        },
        "here": { "inCluster": true, "user": "u:ops" }
      }
    }
  }
}
```

Per cluster (`adapters.kubernetes.clusters.<name>`, name `[A-Za-z0-9_-]+`):

- `kubeconfig` — a kubeconfig file, read at configuration; relative
  certificate paths in it are taken from its folder. Or `inCluster: true`.
  One of the two is required.
- `context` — the kubeconfig context to use (default: its
  `current-context`).
- `user` — the cluster's owner, as for Claude Code projects: a DID, `u:<name>`,
  `"public"` or `"venue"` (the default). That principal and their agents may
  use it; anyone else needs a delegation from them.
- `namespaces` — the only namespaces the venue reaches on this cluster,
  whatever a caller holds. With a list, cluster-wide objects (nodes,
  namespaces, CRDs, cluster roles) are out of reach. Without one, everything
  the venue's credentials allow is.
- `description` — shown to callers by `kubernetes:clusters`.

A call names no namespace to use the cluster's default: the kubeconfig
context's namespace (or the pod's, in-cluster) when the allow-list admits it,
else the first allowed namespace, else `default`.

**Authority.** `kubernetes/read` (get, list, logs, kinds, wait, overview, health) and
`kubernetes/write` (apply, delete, secret, scale, restart) on `<owner>/kubernetes/<cluster>/<namespace>`
for objects in a namespace, or on `<owner>/kubernetes/<cluster>` for
cluster-wide objects, which also covers every namespace; `kubernetes` covers
both abilities. A call is refused before anything is sent to the cluster unless
its caller holds a grant on the cluster, its default namespace, an allow-listed
one, or a namespace the call names (in `namespace`, or in the objects of a
manifest). So a caller granted only some other namespace names it in every call,
and `clusters` does not list the cluster to them. Every request to the API
server also needs the caller's outbound HTTP authority for its URL
(`outbound/http/<method>`, see [OUTBOUND.md](OUTBOUND.md)); the API server is
the operator's endpoint, so it passes the address policy. Redirects are not
followed. The venue's own Kubernetes credentials are the ceiling: grants divide
what that account may do. Write access to a namespace lets a caller run any pod
the account may create there, and so reach that namespace's Secrets, so give the
venue an account limited to what any granted caller may do.

**A limited account.** A ServiceAccount bound to the `edit` role in one
namespace may manage workloads there and nothing elsewhere. Its long-lived
token, and the cluster's CA certificate, come from a Secret the cluster fills
in:

```bash
kubectl create namespace covia-test
kubectl -n covia-test create serviceaccount covia-venue
kubectl -n covia-test create rolebinding covia-venue-edit --clusterrole=edit --serviceaccount=covia-test:covia-venue
kubectl apply -f - <<'EOF'
apiVersion: v1
kind: Secret
metadata:
  name: covia-venue-token
  namespace: covia-test
  annotations:
    kubernetes.io/service-account.name: covia-venue
type: kubernetes.io/service-account-token
EOF
```

Then build the venue's kubeconfig from that Secret alone, so it holds no
other credentials:

```bash
kubectl -n covia-test get secret covia-venue-token -o jsonpath='{.data.ca\.crt}' | base64 -d > ca.crt
kubectl --kubeconfig covia.kubeconfig config set-cluster k8s --embed-certs --certificate-authority=ca.crt \
  --server="$(kubectl config view --minify -o jsonpath='{.clusters[0].cluster.server}')"
kubectl --kubeconfig covia.kubeconfig config set-credentials covia-venue \
  --token="$(kubectl -n covia-test get secret covia-venue-token -o jsonpath='{.data.token}' | base64 -d)"
kubectl --kubeconfig covia.kubeconfig config set-context covia --cluster=k8s --user=covia-venue --namespace=covia-test
kubectl --kubeconfig covia.kubeconfig config use-context covia
```

Name `covia.kubeconfig` as the cluster's `kubeconfig`, with
`"namespaces": ["covia-test"]`, so the venue asks for nothing the account
cannot do.

Operations (`v/ops/kubernetes/…`; `cluster` may be left out when the caller
can use only one):

- `clusters {}` — the clusters the caller may use, with default namespace,
  allow-list (`"all"` when none), and whether each answers now with its
  version, or why not.
- `resources {cluster?, filter?, refresh?}` — the kinds a cluster serves,
  custom resources included, from its API discovery (cached for five
  minutes; a kind it does not know is looked for again in a fresh discovery
  once the cached one is more than 30 seconds old, or once `apply` has
  defined a custom resource; `refresh: true` forces one).
- `get {kind, name, namespace?, apiVersion?}` — one object.
- `list {kind, namespace?, allNamespaces?, labelSelector?, fieldSelector?,
  limit?, continue?, full?}` — the server's table, the columns `kubectl get`
  prints (`columns` and `rows`, with a Namespace column when the list spans
  namespaces), or the objects with `full: true`. At most 500 a page (default
  100); `continue` fetches the next. `allNamespaces` (or `namespace: "all"`)
  lists the whole cluster for a caller who may read all of it, otherwise each
  namespace the caller may read (`namespaces`), found as `overview` finds
  them: up to `limit` objects from each, and `note` names those that have
  more, since no one token continues several lists.
- `logs {pod, namespace?, container?, tail?, since?, previous?, timestamps?}`
  — a container's last lines (default 200, at most 10 000, cut at 256 KiB).
  `pod` may name a workload as `kind/name` (Deployment, StatefulSet,
  DaemonSet, ReplicaSet, Job, ReplicationController, Service): its newest
  ready pod is read and the others are listed in `otherPods`.
- `apply {manifest, namespace?, dryRun?, force?}` — server-side apply under
  field manager `covia`. `manifest` is YAML or JSON text of one or more
  documents, an object, an array, or a `List`, at most 100 objects;
  Namespaces and CRDs are applied first. What the server owns
  (`status`, `resourceVersion`, `uid`, `managedFields` and the like) is left
  out, so an object read with `get` can be applied back. Every object is
  resolved and authorised before any is sent; the first failure stops the
  apply, and its message names what was applied before it and what was not
  attempted. Each object reports `created` or `configured`.
- `delete {kind, name, namespace?, propagation?, dryRun?}` — background
  propagation by default. Deleting an object that is not there succeeds with
  `deleted: false`.
- `secret {name, namespace?, type?, generate?, values?, from?, rotate?}` —
  creates or updates a Secret without its values passing through the caller.
  Each of `generate`, `values` and `from` maps Secret keys to what goes in
  them, and a key may appear in only one. `generate` makes a value in the
  venue: `password` (32 letters and digits), `token` (32 random bytes as hex)
  or `ed25519-seed` (a seed as hex, the form of a venue's `seed` setting).
  `values` stores text the caller gives. `from` copies one of the caller's
  own secrets (`s/NAME`), resolved with `secret/use` for the API server as
  destination; another principal's secret is refused, since a value in a
  Secret can be read back from the cluster. The cluster is the only store:
  nothing is kept in the venue or written to a secret store. Keys already in
  the Secret are kept, a generated key is made again only when `rotate` names
  it (`true` for all), and nothing is written when nothing changes. Writes
  use the field manager `covia-secret`, apart from `apply`'s `covia`, and
  never overwrite what another writer did after the Secret was read: a new
  Secret is a create, refused if it already exists, and an existing one is a
  server-side apply carrying every key and the `resourceVersion` the keys
  were read at, refused if the Secret has changed since. Either refusal is a
  conflict whose message says to call again. A new Secret's `type` defaults to `Opaque`; an existing one's cannot change. The
  result is `{cluster, namespace, name, type, result: created | updated |
  unchanged, keys}`, describing each key by `bytes` and `source`
  (`generated`, `kept`, `value` or `from`), and an `ed25519-seed` key by the
  `accountKey` and `did` its seed makes, reported again whenever the seed is
  kept, or by a `note` when the value kept there is not a seed. No value is
  ever returned.
- `scale {kind, name, replicas, namespace?}` — sets a workload's replica
  count (0 to 100 000) through its `scale` subresource, as `kubectl scale`
  does: a merge patch under field manager `covia-scale`, so the count never
  becomes part of what `apply` owns. Kinds without a scale subresource are
  refused with those that have one. Asking for the count it already has
  writes nothing (`result: unchanged`); otherwise `result: scaled`, with
  `previous`.
- `restart {kind, name, namespace?}` — replaces the pods of a Deployment,
  StatefulSet or DaemonSet, as `kubectl rollout restart` does: the pod
  template's `kubectl.kubernetes.io/restartedAt` annotation is set to the
  venue's time by a merge patch under field manager `covia-restart`, and the
  controller rolls the pods out by its update strategy. A paused Deployment
  says so in `note`.
- `wait {kind, name, namespace?, for?, timeout?}` — waits until an object is
  `ready` (the default), `deleted`, or has `condition=<Type>` (or
  `condition=<Type>=<Status>`; the type is matched without regard to case),
  by watching it, and answers `{met: true, for, state}`. Ready is judged as
  `kubectl rollout status` judges it: a Deployment, StatefulSet or DaemonSet
  whose rollout is complete (one whose update strategy is `OnDelete` only needs
  its pods ready, as nothing replaces them until they are deleted; a paused
  one says so), a ReplicaSet with its replicas ready, a Pod whose
  Ready condition is True, a complete Job, a bound PersistentVolumeClaim, a
  Service with an address (a LoadBalancer's external one), and any other kind
  with a Ready condition that is True. `timeout` is a duration (`30s`, `5m`,
  `1h`) or seconds, default 4 minutes (inside an agent's default
  `toolCallTimeoutMs`), at most an hour; `0` looks once. On
  timeout the job fails with `UnavailableException` saying where the object
  stands and, for a workload, up to five of its pods that are not ready and
  why (a container waiting and its reason, how its last run ended, a pod that
  cannot be scheduled, a Ready condition that is False though the containers
  are ready). What will not change by itself fails at once with
  `InvalidStateException`: a rollout past its progress deadline, a failed Job
  or Pod, a Pod that has run to completion. An object deleted while awaited is
  `NotFoundException`. Each watch lasts at most 50 seconds, within the
  client's read timeout, and a longer wait watches again from where it was.
  Cancelling the job ends the watch.
- `overview {namespace?, allNamespaces?}` — what a cluster looks like, from
  one survey of what the caller may read. Without a `namespace` that is the
  whole cluster for a caller who may read all of it (on a cluster without an
  allow-list), otherwise each namespace the caller may read within the
  allow-list; on a cluster without one, those namespaces are found by
  listing the cluster's with the venue's account. The survey reads nodes,
  namespaces, storage classes, pods, Services, claims, Warning events,
  Deployments, StatefulSets, DaemonSets, ReplicaSets (their metadata only),
  Jobs, CronJobs, EndpointSlices and Ingresses, never Secrets. It reads every
  list to its end, in pages of 500, up to 5000 objects of a kind in a
  namespace, eight lists at a time. What it cannot read is listed in
  `unchecked` as `{what, why}`: a kind the cluster does not serve, a list its
  RBAC refuses, the cluster-wide kinds when the caller may not read the whole
  cluster, or a list cut at 5000. The call fails only when nothing could be
  read. The result has `server`, `version`, the scope (`allNamespaces` or
  `namespace`), `nodes` (`count`, `ready`, `cordoned`, `roles`, allocatable
  `cpu` and `memory`, `kubeletVersions`, and, when every pod was read,
  `cpuRequested` and `memoryRequested`: what the unfinished pods placed on
  nodes request, as the scheduler reckons it), `namespaces` (a table with a row
  per namespace counting its Deployments, StatefulSets, DaemonSets, Jobs,
  CronJobs, pods, Services, Ingresses, claims and problems, null where a kind
  could not be read), `extensions` (each API group beyond Kubernetes' own,
  with up to ten of its kinds), `managers` (each field manager that writes
  Deployments, StatefulSets, DaemonSets or CronJobs, with how many; Kubernetes'
  own controllers and status or scale writers are left out),
  `storageClasses`, and the `problems` and `inProgress` counts that `health`
  gives.
- `health {namespace?, allNamespaces?, since?}` — what is wrong, from the
  same survey and scope as `overview`, judged from each object's state, so a
  fault is reported on every call until it is fixed. `problems` and
  `inProgress` list `{kind, namespace, name, owner?, problem, for?, pods?}`.
  Pods are judged with the Deployment (through its ReplicaSets, or their
  template hash when those were not read), StatefulSet, DaemonSet or Job that
  owns them, with up to five that explain the finding; `owner` names a
  controller that was not judged instead. Each holds at most 50, and `note`
  says how many there are. Problems are:
  - a workload past its progress deadline, or with a pod whose container
    waits for a reason that does not clear by itself (`CrashLoopBackOff`,
    `ImagePullBackOff`, `ErrImagePull`, `ErrImageNeverPull`,
    `InvalidImageName`, `CreateContainerConfigError`,
    `CreateContainerError`, `RunContainerError`), or that has ended after an
    earlier restart and waits for the next, as a crash loop shows for part of
    each back-off;
  - a pod stuck terminating more than 10 minutes past its grace period;
  - a failed Job, named with its CronJob, until that CronJob succeeds again,
    or a running one whose pods cannot run;
  - a pod of its own that failed (an eviction says why) or fails as above;
  - a claim whose volume is lost;
  - a Service with no ready endpoint whose selector matches no pod, saying so
    when its workload is scaled to 0, or whose pods could not be read; and one
    whose ready pods have no container port of the name its `targetPort` gives
    (a wrong port number cannot be told from the cluster's state);
  - a node that is not Ready, is under memory, disk or PID pressure, has its
    network unavailable, or is cordoned;
  - pods restarted within `since`.

  These are `inProgress` for 10 minutes (Kubernetes' default progress
  deadline), then problems:
  - a workload rolling out;
  - a pod starting or waiting to be scheduled;
  - a claim waiting for a volume from a storage class that binds at once or
    does not exist (a class that binds on first use waits for a pod, which is
    judged itself);
  - a LoadBalancer waiting for an address;
  - a Service with no ready endpoint whose matching pods are not ready yet, or
    are ready and not yet among its endpoints.

  For a workload the 10 minutes count from the first of these that is known:
  its longest-unready pod, a pod of it being replaced, a Deployment's last
  progress, or the last change recorded on the object (its `managedFields`
  times); a workload with none of them stays in progress. For a pod they
  count from when it stopped being ready, for a Service from its pods, and
  for a claim or LoadBalancer from its creation. `warnings` are the newest 50 Warning
  events last seen within `since` (from `series.lastObservedTime`,
  `lastTimestamp` or `eventTime`), each `{object, reason, message, count,
  last}`. `since` is a duration or seconds, default 1 hour, the cluster's
  default event lifetime. `checked` counts the workloads, jobs, pods, nodes,
  claims and services judged, leaving out any that could not be read, and
  `checkedAt` is the venue's time. Custom
  resources are not judged.

Written for agents: a kind may be named as `kubectl` names it (`Deployment`,
`deploy`, `deployments`, `deployments.apps`) and a name may carry its kind
(`deployment/web`). Names are letters, digits and `. _ : -`, and an
`apiVersion`'s version a DNS label, so nothing a caller writes can change the
request's path; common alternative field names are taken (`ns`,
`labels`, `tailLines`…) and a field an operation does not take is refused
with those it does. Objects come back without `managedFields` or kubectl's
last-applied copy, and a Secret's values are replaced by their sizes, so they
never reach a model. A refusal says what was attempted in the venue's words,
then what the cluster said (`Kubernetes says: …`): the cluster's 401 is a
`ConfigurationException`, 403 a `ForbiddenException` naming its RBAC, 404
`NotFoundException`, 409 `ConflictException` (suggesting `force: true` on
apply), 400 and 422 `InvalidInputException`, 429 and 5xx or an unreachable
server `UnavailableException`. The module ships a family of agent skills at
`v/skills/kubernetes`: `kubernetes`, also at `v/skills/root/kubernetes` so
general agents see it, which opens `kubernetes-deploy`,
`kubernetes-troubleshoot`, `kubernetes-monitoring`, `kubernetes-operations`,
`kubernetes-secrets`, `kubernetes-networking` and `kubernetes-venue`.

**Alerts from Alertmanager.** Alertmanager can hand its alerts to an agent as
tasks, through the agent's own A2A endpoint ([A2A protocol](#a2a-protocol)).
It needs Alertmanager 0.32 or later, whose webhook receiver takes a `payload`,
an `a2a` block in the venue's config, and `acceptTasks: true` in the agent's.

1. As the agent's owner, create an access token that can ask this agent and do
   nothing else, and put the `token` it returns in a file Alertmanager can
   read. Use `POST /api/v1/run`: a job's record hides the token.

   ```json
   {
     "operation": "v/ops/token/create",
     "input": {
       "name": "alertmanager",
       "access": { "a2a": {} },
       "caps": [{ "with": "<ownerDID>/g/<agentId>", "can": "agent/request" }]
     }
   }
   ```

2. Add a receiver, and name it in a route:

   ```yaml
   receivers:
   - name: covia
     webhook_configs:
     - url: https://venue.example.com/a2a/<ownerDID>/g/<agentId>
       max_alerts: 20
       http_config:
         authorization:
           credentials_file: /etc/alertmanager/covia-token
       payload:
         jsonrpc: '"2.0"'
         id: alertmanager
         method: SendMessage
         params:
           configuration: { returnImmediately: true }
           message:
             role: ROLE_USER
             messageId: alertmanager
             parts:
             - text: '"Alertmanager notification, {{ .Status }}. Find the cause and report it."'
             - data: '{{ .Alerts | toJson }}'
   ```

Alertmanager reads each value of `payload` as YAML once it is filled in, so
text keeps its double quotes inside the single ones. Each notification, firing
or resolved, starts a session of its own; a `contextId` beside `messageId`,
the id of a session the owner has with the agent, without `0x`, keeps them in
that one. Alertmanager groups and repeats alerts, and tries again when the
venue does not answer or refuses the token, which its log shows. A malformed
message is answered as JSON-RPC answers it, with HTTP 200 and an `error`, which
Alertmanager takes as delivered: send a test alert and see that the task reaches
the agent.

## Agent-visible effective configuration

`GET /api/v1/status` and `v/ops/venue/show-config` include `access.publicCaps`:
`disabled`, `read-only`, `unrestricted` or `custom`. This summarises anonymous
access without exposing custom capability resources, owners or paths. Clients
must not infer permission for a particular write from `custom`; enforcement
continues at each operation.

`v/ops/venue/show-config` returns the small, effective subset of venue
configuration that clients and resident agents need in order to behave
correctly. It is read-only and available under the normal public `v/` read
scope. The result includes:

- venue identity and advertised URL;
- agent defaults, Job-recording policy and scheduled-Job tracking;
- state durability, content backend and upload limit;
- public access and protocol availability;
- rate/admission limits and output-validation mode; and
- sorted active adapters plus only the settings each adapter explicitly
  publishes through its `publicConfig()` allow-list.

This is an allow-list assembled from typed effective getters, not a raw config
dump with guessed redaction. It never includes store or module paths, dynamic
module policy, bind/CORS/SSRF or DID allow-lists, OAuth/client configuration,
adapter-private settings, credentials, or secret references. New fields require
an explicit publication and schema decision. Operators needing the full live
registry and effective adapter configuration use the separately authorised
`v/ops/venue/adapters` operation.

## Runtime adapter lifecycle

This section is the operator reference. Adapter implementation and lifecycle
contracts are documented in [ADAPTERS.md](ADAPTERS.md#lifecycle-and-configuration).

```json
{
  "dynamicModules": {
    "enabled": true,
    "dir": "modules",
    "anyPath": false
  }
}
```

The `venue` adapter exposes venue-owned operations that change the adapter
set of a *running* venue without a restart. Its public `show-config` operation
above is intentionally outside this administrative group:

| Operation | Effect |
|-----------|--------|
| `v/ops/venue/adapters` | Registry view: every registered adapter (active **and** disabled) with `enabled`, `status` (`running`, `failed` or `disabled`), a failed adapter's `reason`, `kernel`, owning `module`, effective `config` and `operations`, plus loaded `modules` |
| `v/ops/venue/adapter/disable {name}` | Remove an adapter from live dispatch and `v/info/adapters/<name>`, and stop its workers: a messaging adapter's bots close their polls and connections. Durable catalog metadata remains; the instance is retained and in-flight jobs finish |
| `v/ops/venue/adapter/enable {name}` | Restore it and start its workers again (offering its settings and installing it first if it never was, having refused them). Its jobs are already its own: enabling does not recover them again. If it refuses its settings or fails to start, it stays enabled but failed and the call fails with the reason |
| `v/ops/venue/adapter/configure {name, config, merge?}` | Apply a new effective configuration (`adapters.<name>` shape). The adapter may refuse it with an error, and it is offered its previous configuration again; if it refuses that too, it is stopped and left failed. The caller gets the configuration now in force; the job's record shows `config` as hidden |
| `v/ops/venue/adapter/restart {name}` | Stop an enabled adapter, running or failed, offer it its effective configuration again and start it. If it fails again, it stays failed and the call fails with the reason |
| `v/ops/venue/module/load {module, sha256?}` | Load a module jar; its adapters and declarations overwrite existing names and paths, and each adapter takes its settings from `adapters.<name>` as they stand, so `adapter/configure` can set them before a reload. A setting an adapter refuses fails the load with a configuration error and leaves nothing of the module loaded |
| `v/ops/venue/module/unload {name}` | Remove a module's live adapters and introspection, close resources and its classloader; catalog metadata remains |

**Authority.** All of these are venue administration: they need venue
authority ([VENUE_AUTHORITY.md](./VENUE_AUTHORITY.md#how-it-works-today)) on
`<venue DID>/adapters`, the same model as `user:create`: `admin/adapter/read`
to list adapters and `admin/adapter/manage` for the rest.
Ordinary authenticated users get `AuthException`.

**Failed adapters.** An adapter that cannot start, at launch, enable or
restart, does not stop the venue, whether it refused a setting in its
`adapters.<name>` block, failed to install, or its start failed (a port in
use, a service out of reach). It stays enabled with `status: failed` and the `reason` in
`v/ops/venue/adapters`, and the log says the same. Until then it is treated as
a stopped adapter: its operations fail with "Adapter `<name>` is not running"
and no reason, and nothing else in the venue uses it, so with `http` failed
outbound requests are refused. Fix the cause (free the port, bring the service
back, or correct its settings with `adapter/configure`), then
`adapter/restart` it. Disabling it clears the failure. A stored adapter state
newer than this build, or a failed adapter that `auth.methods` or
`auth.venueProof` names, still stops the launch. Contract:
[ADAPTERS.md](ADAPTERS.md#an-adapter-that-is-not-running).

**Module policy.** `module/load` and `module/unload` require
`dynamicModules.enabled` (default **off**). By default `module` must be a jar
*name* inside the staging directory `dynamicModules.dir` (default `modules`,
relative to the working directory): no absolute paths, no `..` segments, and
the resolved real path must stay inside the directory. An operator who wants
to install any adapter from anywhere sets `dynamicModules.anyPath: true`,
after which `module` may be any filesystem path (a relative one still
resolves against `dir`). `sha256` pins content exactly as for boot modules.
Loading in-process code is total compromise of the venue; this policy exists
so that the decision stays with the operator.

**Semantics.** An authorised load is an operator decision: the most recently
loaded adapter and catalog declaration wins, including existing adapter names
and paths. Disable and unload remove live dispatch and introspection but leave
durable catalog metadata in place; invoking it fails if no adapter is live,
and a later load overwrites it. In-flight jobs keep their adapter
reference and finish; anything that re-resolves the adapter by name
(multi-turn messages, restart recovery) fails at that point of use — the
same rule as `mcp:remove-server`. Unloading closes `AutoCloseable` adapters
and the module classloader, but JVM class unloading is best-effort (JDBC
`DriverManager`, JNI and lingering references can pin a loader); "unload"
means deregistered and released, not guaranteed collected. The live runtime
adapter set is **not persisted**: after a restart the venue config
(`adapters.*`, `modules`) is authoritative again. Catalog metadata is lattice
state and may remain until overwritten or explicitly deleted.

## A2A protocol

```json
{
  "a2a": {
    "defaultChatOp": "v/test/ops/echo",
    "agentInfo": {
      "name": "My Venue Agent",
      "description": "What this agent does",
      "organization": "Acme",
      "providerUrl": "https://acme.example",
      "skills": [
        {"id": "quote", "name": "Quotes", "description": "Prices a job",
         "tags": ["sales"], "examples": ["Price a kitchen"]}
      ]
    }
  }
}
```

Enables the A2A (Agent-to-Agent) protocol. Off by default — the endpoints are
registered **only** when an `a2a` block is present. Without it, `POST /a2a` and
`GET /.well-known/agent-card.json` return `501` with a hint pointing back here
(rather than an indistinguishable 404).

- `defaultChatOp` — the operation invoked on a fresh `SendMessage` (no
  `taskId`). Its Job becomes the A2A Task; its output becomes the Task's
  artifact. `v/test/ops/echo` needs no LLM secret and is handy for smoke tests;
  point it at an `llmagent`/`agent` chat op for a real agent.
- `agentInfo` — surfaced in the agent card (`name`/`description`, plus
  `organization`/`providerUrl` for the card's `provider`). All optional.
- `agentInfo.skills` — the `skills` the card lists: each has a unique `id`, a
  `name` and a `description`, and may have `tags` and `examples`. Left out, the
  card lists one skill, `chat`, made from its name and description, or none when
  there is no `defaultChatOp`; `[]` lists none.

An agent's own card takes its name and description from the agent's config, and
its skills from `a2a.skills` there, in the same shape. Left out, it lists the
agent as one skill. These describe the agent to other agents and grant nothing;
they are not the config's `skills`, which the agent itself loads.

Every card names the bearer token a caller signs in with in `securitySchemes`,
and has `securityRequirements` when nobody can use it without one: the venue's
card while public access is off, an agent's card unless the agent admits
`"anyone"`.

**Auth note:** `SendMessage` calls the configured `defaultChatOp` as the
calling identity. It is a bound endpoint, so no generic `invoke` grant is
required. The operation still enforces its resource authority: a pure echo
can run under the read-only public scope; a protected action can be refused.
The agent-card GET is public and works regardless.

**Per-agent endpoints (COG-14):** beyond the front door, every hosted agent is
addressable at `POST /a2a/<ownerDID>/g/<agentId>` (JSON-RPC `SendMessage` →
`agent:request` task Job = A2A Task, which needs `acceptTasks: true` in the agent's config; `GetTask`, `CancelTask`,
`SubscribeToTask`, `GetExtendedAgentCard`), with its card at the A2A well-known
path below that base. Private by default: whoever may ask the agent may use
the endpoint — the owner, a caller the agent's `config.accepts` admits, or one
presenting an `agent/request` UCAN in `X-Covia-Ucans`. Anyone else gets an
existence-hiding 404 (anonymous) or 403 (authenticated). Each request is the
asker's own Job, and the agent serves it as itself, its tool calls under its
own `config.caps`, so `caps` is what the owner offers everyone the agent
admits; set it as tightly as the public should get, or publish a dedicated
public agent. An external agent's backend acts with its controller's
authority, so admitting a caller to one admits it to that backend. Task calls
reach only the asker's own tasks for that agent.

`a2a: {public: true}` publishes the card; it admits nobody. `accepts:
"anyone"` lets anonymous callers ask. They ask as the venue's public
principal when public access is enabled. The target's `accepts: "anyone"`
provides the action authority; the bound endpoint needs no `invoke` grant.
Following tasks needs explicit `job/read` on the public principal's jobs,
which the read-only public default grants.
Every anonymous caller is that one principal, so they share its jobs: under a
read-only scope any of them can read an anonymous task by its id, and none can
cancel it. An older config with `a2a.caps` on a public agent reads as
`accepts: "anyone"`; `a2a.caps` bounds nothing, and beside an `accepts` that
says otherwise it is refused at create and update. Wire method names are
SDK-style (`SendMessage`, not `message/send`). The full addressing, discovery
and publication model is in [A2A_AGENTS.md](./A2A_AGENTS.md), the
implementation companion to COG-14; who may ask an agent and what it does then
is in [A2A_INTERACTION_AUTHORITY.md](./A2A_INTERACTION_AUTHORITY.md).

Minimal authenticated per-agent request:

```bash
# The base URL is also the URL given to a standard A2A card resolver.
AGENT_URL="$VENUE/a2a/$OWNER_DID/g/$AGENT_ID"
curl -sS "$AGENT_URL/.well-known/agent-card.json" \
  -H "Authorization: Bearer $TOKEN"

curl -sS "$AGENT_URL" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  --data '{
    "jsonrpc": "2.0",
    "id": "send-1",
    "method": "SendMessage",
    "params": {
      "message": {
        "role": "ROLE_USER",
        "parts": [{"text": "Hello"}],
        "messageId": "message-1"
      }
    }
  }'
```

The result holds an A2A Task under `task`. Poll its `id` at the same `AGENT_URL` with
`{"jsonrpc":"2.0","id":"get-1","method":"GetTask","params":{"id":"<task-id>"}}`.
The `Authorization` header may be omitted only when the agent accepts
`"anyone"` and `auth.public.caps` lets anonymous callers ask.

`SendMessage` answers with the Task, `{"task": {...}}`: its `id` is the Job id and
`contextId` is the session id. As A2A 1.0 (§3.2.2) specifies, it waits for the Task
to finish, or to stop for input or sign-in, for a new Task or a continued one. To be
answered at once instead, send `"configuration": {"returnImmediately": true}` beside
`message`.

The wait lasts 120 seconds at most, as for `/invoke?wait=true`, and the answer is then
the Task as it stands, still working. This departs from A2A, which sets no limit: an
agent may leave a Task open for days, and a caller whose connection is cut while
waiting never learns the Task's `id`, without which it can't ask for the answer. So a
client treats a Task that is still working as an ordinary answer, and follows it.

`historyLength`, in that `configuration` or in `GetTask`'s parameters, limits the
Task's `history` in the answer to that many of the most recent messages; `0` leaves
them out. The Task keeps them all.

Neither the limit on the wait nor a caller who hangs up ends the Task, so a turn may run for
minutes, days, or longer without crossing a protocol timeout or changing identity.
Follow it with `GetTask`, whose result is the Task itself, or open `SubscribeToTask`
at the same endpoint for SSE updates. Both read the same Job record and converge on
the same terminal state; closing an HTTP request or SSE connection does not fail or
cancel it.

Outbound calls use imported A2A agent Assets. Import with
`v/ops/a2a/import-agent`, then invoke `agent-card`, `send`, `get-task`, or
`cancel` with `agent: "w/a2a/agents/<name>"`. The Asset may describe a standard
A2A URL or a Covia agent at a local/remote venue; the latter still uses the
standard per-agent A2A endpoint above. Authentication bindings retain only a
caller-owned `s/NAME` SecretStore reference and support card-declared API-key
and HTTP-Bearer schemes. UCAN authority is not relayed over A2A; use native Grid
operations for Covia-to-Covia authority and identity. All outbound URLs pass
the HTTP adapter's SSRF checks and operator allow/block lists.

## Embedded Convex peer (`adapters.convex-peer`)

Run a temporary, single-peer consensus network inside this venue for
testing. The peer is off by default. This example also selects it for
the venue's ordinary Convex client operations.

```json
{
  "adapters": {
    "convex-peer": { "testNetwork": true },
    "convex": { "peer": "local" }
  }
}
```

Listener-free launch and explicit loopback binding need Convex 0.8.21.

- `testNetwork: true` starts a fresh network with an in-memory store and
  a new peer key. There is no upstream sync, outbound peering or faucet.
  Its genesis is independent of Protonet. Never use this ledger to
  validate a Protonet account or infer trust in a lattice P2P node.
- Omit `port` to open no network socket. An explicit integer from 0 to
  65535 opens plaintext Convex TCP on `127.0.0.1` only. Zero requests an
  available port. Other processes on this machine can then use the
  Convex protocol directly, outside venue access checks.
- Optional `genesisKey` is the 64-digit hexadecimal **public** account key
  for the funded genesis account (`#11`). Use a dedicated test key.
  For example, before launch generate a dedicated held key with
  `v/ops/crypto/generate-key` and `{"keyring":true}`. Set `genesisKey` to the
  returned public `accountKey` without its `0x` prefix. Never put the seed
  in peer configuration. With no setting, the peer controls genesis and
  the client has no access to that key.

Starting the peer leaves the client's configured target unchanged.
With `convex.peer: "local"`, call `v/ops/convex/query` with
`{"source":"(+ 20 22)"}` to check that the peer answers. Transactions
through `v/ops/convex/transact` still require the caller's signer. A
stopped or disabled local peer fails the call without trying another
network. To test TCP against the same ledger, configure the client with
`127.0.0.1:<port>` using the actual port reported by status.

For a signed test, query with
`{"peer":"local","address":"#11","source":"[*key* *balance*]"}`.
Check the public key and positive balance before transacting. Use the
held key's returned `did` as `key`, with `key/sign/convex` on that key.
Specify `"peer":"local"` on test calls to refuse any other target.

### Agent controls

The skill `v/skills/convex/convex-peer` provides three tools. Grant
`invoke` on the relevant operations and the listed abilities on
`<venue DID>/convex-peer`. Loading the skill grants no authority.

| Operation | Ability | Behaviour |
|---|---|---|
| `v/ops/convex-peer/status` | `convex-peer/read` | Takes `{}`. Reports `configured` and `running`. A peer also reports `networkId` (full genesis hash), `peerKey` (public key), `statePosition` (executed transitions), `finalityPoint`, `stateTime` (consensus timestamp in epoch milliseconds), `inboundConnections` and, when listening, `port`. Both identifiers are lowercase hex. |
| `v/ops/convex-peer/start` | `convex-peer/manage` | Takes `{}`. Starts only the configured test network. Leaves a running peer unchanged. Returns `{"running":true}`. |
| `v/ops/convex-peer/stop` | `convex-peer/manage` | Pass `{"discardNetwork":"<networkId>"}` to **permanently discard** the ledger. A mismatched ID leaves the peer running. Returns `{"running":false}` when stopped. |

Read status before stopping. If the network ID changed, review the new
network before deciding whether to discard it. Management alone does
not grant status access. Neither operation can choose keys, ports or a
remote source. Stop before changing peer settings. Reapplying identical
settings leaves the current lifecycle state alone.

Cancellation while waiting to start or stop prevents the change. Once
the operation begins changing the peer it can finish after cancellation.
Read status again and compare `networkId` before taking another action.

If the server shuts down independently, status reports `running: false`
and omits the former network ID, port and ledger details. A local query
cannot restart it. An explicit start can create a fresh ledger immediately.
If status still shows a network ID while the peer is unavailable, start
preserves that network. Check the venue logs with the operator.

Venue shutdown, adapter disable, removal and administrative restart also
discard the temporary ledger. A subsequent launch creates a new network
ID even if the same genesis account key is configured. Keep venue-wide
adapter administration separate from a peer manager's grants.

## P2P network (`adapters.p2p`)

```json
{
  "adapters": {
    "p2p": {
      "join": true,
      "peers": [
        { "did": "did:key:z6Mk...", "address": "peers.example.com:18888" }
      ]
    }
  }
}
```

Runs a Convex P2P node inside the venue (`convex-p2p`). Off by default: with
`join` absent or false no node starts, no port opens and `p2p/peers` reports
`joined: false`. The node uses the venue's key, so its identity on the network
is the venue's key-derived `did:key`; it publishes the venue's `name` and any
declared `did` in its signed identity record, where peers list the declared
DID as `alsoKnownAs` (a claim, not a verified identity). The node keeps
its own state in memory and answers peer requests from a separate serving
store. Only the public view enters that store, so a peer cannot retrieve
a private node record by requesting its hash. Alongside discovery the node
can serve [public Social](adapters/SOCIAL.md#public-peer-for-trusted-embedders)
for trusted desktop applications. When joined, it resumes public room
memberships and restores public Social data from the venue store. Local
rooms, archives, credentials and the private peer directory stay off the network.
Authenticated connections in either direction automatically fetch the peer's
[public Social directory](adapters/SOCIAL.md#public-directories), public
profiles and public follows. Hosted users opt into their own node's directory
individually. Joining the network lists no users by default.

- `join` — set to `true` to participate. Registering or enabling the adapter,
  setting a port or configuring a relay alone leaves the node off.
- `relay` — a joined node advertises itself as a relay and forwards signed
  Convex point messages by default. Set `false` for discovery without forwarding.
  This applies to existing `join: true` configurations too. Forwarding uses
  established authenticated routes, including on outbound-only nodes.
  It opens no additional port. The bootstrap list does not restrict whose
  messages the node may forward.
- `peers` — bootstrap nodes dialled at start, each `{did, address}` with a
  `did:key` and `host:port`. Convex keeps redialling them. A list that names
  one node twice is refused.
- `port` — listen for inbound connections. Without it the node only dials
  out, which suits a venue behind NAT; peers then reach it over its own
  connection. `0` takes any free port. The listener binds every interface,
  over plain TCP; nodes authenticate each other by key.
- `url` — the address peers should dial, e.g. `tcp://venue.example.com:18888`;
  needs `port`. Loopback and private addresses are refused unless
  `allowPrivateURL` is true.
- `pollMs` — the longest a connection change waits to raise an event
  (default 1000). Changes to what nodes publish raise one as soon as they
  replicate.

Relaying consumes bandwidth. Convex limits point messages to 256 KiB,
eight hops and up to three next-hop relays. It tracks 4,096 recent message
hashes and rate-limits incoming point messages to 64 per connection and
1,024 per node per second. These are forwarding limits. They provide
neither a bandwidth quota nor a bound on the separate identity registry.
The relay keeps no message archive, starts no jobs and grants no access
to venue operations. Routing metadata is visible to relays. Private messages
encrypt the body for the destination node. The [venue request relay](RELAY.md)
is configured separately.

Convex can dial nodes learned from peers. `v/ops/p2p/peers` reads the
venue's peer snapshot and requires `p2p/read` on `<venue DID>/p2p`.
It lists at most 200 nodes, connected ones first, then those that declare a
relay, then the latest updated, and counts all it knows in `total`. A name or
version that isn't one line of at most 64 characters, or an address that isn't
written as a DID or URL of at most 256, is left out, and at most eight
transports are shown.
`v/ops/p2p/connect` needs `p2p/manage` on the same resource and adds a
peer to dial for the life of the node, unless its job is cancelled before it
connects, or fails, as when the peer refuses the first exchange of records. An embedding host subscribes to
peer changes with `engine.findAdapter(P2PAdapter.class).subscribe(listener)`.

Trusted in-process desktops can borrow `P2PAdapter.node()` to use native
Convex lattice components directly. The adapter can be absent and the node
is null while offline. The handle gives full node access. Keep it out of
agent tools and remote responses. The adapter owns the node and closes it.
Close your watches and discard borrowed components on stop, settings changes
or replacement. Look up the current adapter and node again before resuming.
`findAdapter` returns null while the adapter is disabled or failed. Disabling the
adapter takes the node offline; reconfiguring it restarts the node. A node
that cannot launch, such as on a port in use, leaves the adapter failed with
the venue running; `venue:adapter/restart` launches it again. A runtime change
it cannot launch with is refused, and the node carries on with the settings it
had.

### Private saved peers

An authenticated user, venue or agent has its own directory of saved
node keys. An agent keeps its own choices even when it has all its owner's
permissions. Public and anonymous callers have no directory. The active
principal selects the directory. No operation accepts an owner argument.

Grant each ability on `<account DID>/x/p2p` in addition to permission to
invoke the operation. For an agent this resource is in its owner's account.
Venue-wide `p2p/read` and `p2p/manage` give no access to the directory.

| Operation | Ability | Input and result |
|---|---|---|
| `v/ops/p2p/saved` | `p2p/saved/read` | `{}` returns `{"peers":[{"did":"…","name":"Desk"}]}` sorted by DID. An unnamed entry omits `name`. |
| `v/ops/p2p/save` | `p2p/saved/save` | `{"did":"…","name":"Desk"}` saves the key and replaces its local name. Omit the name or supply an empty string to clear it. Returns `{"saved":true}`. |
| `v/ops/p2p/forget` | `p2p/saved/forget` | `{"did":"…"}` removes the key and label. Returns `{"removed":true}` if present, otherwise `{"removed":false}`. |

Use a canonical Ed25519 `did:key`. Names are trimmed plain text up to
64 Unicode code points. Control and format characters and a leading
`<html>` in any case are refused. Names are private display preferences.
Treat them as untrusted text.

The directory is private venue state and survives restarts. It works with
`join: false`. Disabling the adapter takes all its operations offline.
Deleting an agent removes its directory. Deleting the account removes all
its directories. Saving or forgetting never dials, changes trust, grants
permission or publishes data. Neither saved membership nor local names
appear in the venue's peer snapshot or peer events. Recorded edits hide
the input key and label. Normal job history rules apply to operation
results, including a recorded list. Embedded hosts can use the
[job-free interface](EMBEDDING.md#private-saved-peers).

### P2P responsibilities

Use the Covia adapter as the normal interface to Convex Lattice P2P for
both headless venues and embedded applications.

| Layer | Responsibilities |
|---|---|
| Convex Lattice P2P | Discover nodes, validate and replicate signed records, maintain routes and transport messages. General-purpose peer directories, relay selection and future NAT traversal such as hole punching belong here. |
| Covia | Manage the node with the venue's key and settings. Enforce permissions and expose operations, snapshots and change events. Covia defines the meaning of venue and agent offers, admission and job execution. |
| Embedding application, such as [Tau](https://github.com/covia-ai/tau) | Use the private directory for saved peers and local labels. Choose which peers and routes to display and keep visibility settings local. |

For a capability useful to any lattice node, reuse the Convex component
or request it upstream, then expose it through the adapter as needed.
For example, Convex should interpret advertised relay IDs so each host
can use the same result without parsing raw lattice records.

An application can save a `did:key` privately without dialling the node,
publishing the key or creating a social follow. Adding a peer to bootstrap
settings causes the venue to dial it. Publishing a directory requires
explicit opt-in and a separate choice about what to share.

The venue keeps connection state local. `connected: true` reports an
authenticated connection to the node key. `relay: true` is an
offer to forward messages. `reach: "relay"` means a disconnected node
listed a point of presence. The snapshot exposes neither the relay IDs
nor the path a message took. Discovery alone verifies no venue alias or
agent identity and grants no permission to invoke a service.

## Tailscale (`adapters.tailscale`)

```json
{
  "adapters": {
    "tailscale": { "socket": "/var/run/tailscale/tailscaled.sock" }
  }
}
```

Reads the Tailscale daemon on the venue's host: `tailscale:status`,
`tailscale:peers` and `tailscale:whois`, each venue-owned and requiring
`tailscale/read` on `<venue DID>/tailscale`. The venue does not join a
tailnet itself: install Tailscale on the host and log it in, and the venue's
port is reachable from the tailnet unless the venue binds only to loopback.
The operations fail as unavailable while the daemon is not running. Design,
answer shapes and platform notes are in
[adapters/TAILSCALE.md](adapters/TAILSCALE.md).

- `socket` — the daemon's LocalAPI socket: a Unix domain socket path, or a
  Windows named pipe (`\\.\pipe\...`). Defaults to the daemon's standard one
  for the platform; set it for a daemon run with `--socket`.

On Windows the pipe needs Java 25 or later; run the venue with
`--enable-native-access=ALL-UNNAMED` (as for the Python adapter) to keep the
JVM from warning about the native call that opens it.

## Secrets bootstrap

Per-venue config can pre-populate the encrypted per-user secret stores at startup:

```json
{
  "secrets": {
    "venue":  { "OPENAI_API_KEY": "sk-..." },
    "public": { "OPENAI_API_KEY": "sk-...", "ANTHROPIC_API_KEY": "sk-ant-..." },
    "did:key:z6MkAlice...": { "FOO": "bar" }
  }
}
```

Top-level keys resolve as follows:
- `"venue"` → the venue's own DID (used by venue-internal operations and self-issued requests)
- `"public"` → `<venueDID>:public`, the default identity for unauthenticated callers
- Anything else → a DID, or `u:<name>` for a user of this venue ([AUTHORITY.md](AUTHORITY.md#where-names-resolve)); a key naming no principal here is skipped with a warning

Each named secret overwrites any existing value under that name for that user — config is the source of truth at launch. Names not listed are left untouched. Per-secret failures log a warning but do not fail startup. Values are never logged.

Using a secret is an action on `<owner>/s/NAME` requiring the `secret/use`
ability, checked wherever a secret is resolved, whoever names it: the caller
(`s/NAME` in an input, `bearerSecret`, `secretHeaders`, a `{s/NAME}` url
placeholder) or the operation it invokes (an operation's `secretKey` default,
an MCP bridge's `auth`). A plain `s/NAME` is the caller's own secret. A user
holds the ability over its own secrets and may send them anywhere the SSRF
guard allows; an agent holds it as far as its caps reach, and its harness as
far as its controller's authority does (UCAN.md §5.4); a delegate acting as
the user (`admin/sudo`) uses them as the user does. Another
principal's secret is named as `<did>/s/NAME` and needs a `secret/use` grant
from its owner, which may be bound to a destination: a UCAN whose capability
carries `nb: {url: "https://api.example/"}` lets the holder use the secret
only in requests to that url prefix, for the token's lifetime. There is no
fallback: nothing resolves from the public store or the venue's store unless
a grant says so.

The venue's own secrets are the `"venue"` store above plus the venue process
environment under the same conventional names (`ANTHROPIC_API_KEY`,
`OPENAI_API_KEY`, etc.), which supports process/container secret injection
without persisting a credential in Covia config. The venue uses them as its
own, and its agents as far as their caps reach; anyone else needs a grant from
the venue.
To share a key with every caller, provision it under `"public"` and grant its
use in `auth.public.caps`, bound to the provider:

```json
"auth": { "public": { "caps": [
  { "with": "s/ANTHROPIC_API_KEY", "can": "secret/use",
    "nb": { "url": "https://api.anthropic.com/" } }
] } }
```

Callers then name it as `<venueDID>:public/s/ANTHROPIC_API_KEY`. The default
read-only public scope grants no secret use to anyone; a null `auth.public.caps`
(unrestricted public access) lets every caller use every public-store secret
at any destination.

**Never commit production secrets here.** Intended for personal dev configs in gitignored locations (e.g. `dev/local.json`).
