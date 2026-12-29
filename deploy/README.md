# Deployment Guide

This guide is for Venue operators who want to deploy a minimal working venue for testing and development purposes

> Embedding a venue inside a desktop or single-user app (loopback, self-authenticated, one owner)? See the [Embedded Venue](https://docs.covia.ai/docs/operator-guide/embedded-venue) operator guide for that deployment shape.

## Server Setup

### Capability migration

Before upgrading, review bounded agent, access-token, callable and public
caps used by integrations. Every HTTP send now needs `outbound/http/<method>`
on the acting account's `outbound` resource, in addition to domain and credential
rights. Restrict destinations with `nb.url`; include discovery, poll, download
and redirect destinations as well as the initial call. Do not put resolved
credentials into grants. Prefer an origin restriction for credential-bearing
paths, combined with the appropriate domain and secret rights.

Configured model calls run under harness/controller authority. Keep ordinary
agent templates bounded; a working harness does not require giving its agent
direct access to the model API. Messaging bindings use their current principal
for background work; explicit send/download tools use the tool caller. A local
endpoint you configure, such as `adapters.langchain.ollamaUrl` or a messaging
`apiUrl`, passes address policy; a local URL a caller names needs
`adapters.http.allowedHosts` as well as ordinary egress rights.

Reissue old `outbound/any` grants as `admin/outbound/bypass` only for callers
that should bypass address policy. The bypass alone permits no HTTP requests.
Asset creation now consistently accepts `asset/store` on `a/`; existing broad
grants remain valid and can be narrowed.

The [release capability verification](../venue/docs/CAPABILITY_RELEASE.md)
records the shipped configuration review, local test coverage and the checks
to perform against a specific deployment before promotion.

### Agents that take tasks

An agent takes requests only when its config sets `acceptTasks: true`. An
agent created by an earlier release does not set it, so after the upgrade it
refuses `agent:request` from anyone, a schedule included; chats, messages and
`agent:trigger` still reach it, and the tasks it already holds still run. To
keep such an agent taking requests, set the flag with `agent:update`, whose
config merges over the agent's existing config:

```json
{ "agentId": "<agent>", "config": { "acceptTasks": true } }
```

### Agent history format upgrade

Release the history-aware SDK (1.24.1 or later) and update clients before deploying
the venue's version-1 agent history format. Clients should use the SDK session
transcript accessor, not read a frame's storage fields directly.

The Azure and EC2 QA-venue deploy scripts take a one-time stopped-store backup
under `/home/azureuser/covia-before-history-v1/data` or
`/home/ec2-user/covia-before-history-v1/data` before starting the upgraded venue.
The private backup includes the complete data directory and identity/encryption
keys. It is published only after copying succeeds, and subsequent deploys never
overwrite it. A running venue or failed copy prevents the new binary starting.

For other deployments, take an equivalent backup while the venue is stopped.
Rolling back to a binary without history support requires restoring the entire
backup with its matching keys while stopped, then starting the old image. Keep
the current data separately: restoring the backup loses changes since it was
taken. Prefer fixing forward when possible. See
[agent context migration](../venue/docs/AGENT_CONTEXT.md#13-append-only-history-and-active-context-597).

### Store upgrades

A new version may upgrade the store on its first start, and an older version then
refuses to open it: 0.13 does this to a store from 0.12. Before upgrading, stop
the venue and back up its data directory with its identity and encryption keys.
To roll back, stop the venue, restore that backup and start the old version;
what was written since the upgrade is lost. See
[Venue Migration](../venue/docs/MIGRATE.md).

### Host prerequisites

Have a VM instance with a supported Linux distribution, such as Ubuntu 24.04 LTS, from any
provider (an EC2 instance, an Azure VM or a DigitalOcean Droplet all work). To
run the container image `ghcr.io/covia-ai/covia` instead, see the
[GCP guide](gcp/README.md), whose `deploy.sh` works on any host with Docker.
To run a venue on a Kubernetes cluster, see [Venues on Kubernetes](kubernetes/README.md).

```
sudo apt update
```

## Install Java

Run the venue on Java 25, the version Covia recommends and is tested on, at
25.0.3 or later: before that JDK 25 has JDK-8370887, under which timeouts fire
tens of seconds late and jobs stall. Java 21 to 24 still runs the venue, but is
not maintained, and on Java 21 to 23 a busy venue can stall. The venue logs a
warning at startup on any of these. For example:

```
sudo apt-get install -y openjdk-25-jdk
java -version   # must report 25.0.5.1 or later, or 21.0.13.1 or later for openjdk-21-jdk
```

On x64, use 21.0.13.1, 25.0.5.1 or 27.0.1.1, or a later update of one of them.
Older updates, and Java 22 to 24 and 26, have
[CVE-2026-114938](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell)
("java4shell"): on a processor with AVX-512 VBMI, Base64 input, which any
caller can send, can run code in the venue. Until you can update, start Java
with `-XX:-UseBASE64Intrinsics`. The venue logs a warning at startup when it
runs without the fix or that option.

## Install Caddy

Install Caddy from its official apt repository:

```bash
sudo apt install -y debian-keyring debian-archive-keyring apt-transport-https curl
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | sudo gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | sudo tee /etc/apt/sources.list.d/caddy-stable.list
sudo apt update
sudo apt install -y caddy
```

Configure `/etc/caddy/Caddyfile` for your domain — the `Caddyfile` in this directory is a working starting point. Then start Caddy:

```bash
sudo systemctl start caddy
```

Can also do:

```bash
sudo caddy start --config /etc/caddy/Caddyfile
```

### Tell the venue about the proxy

Behind Caddy every connection reaches the venue from Caddy's own address, so
anything the venue keys on the caller's address — the request rate limiter,
the authentication throttle — would put every caller in one bucket. Add the
proxy to the venue config so it takes the client from `X-Forwarded-For`:

```json
{ "trustedProxies": ["loopback"] }
```

For a venue running as a container published on loopback, the connection
arrives from the Docker bridge instead: use `["172.16.0.0/12"]` (or the
bridge's actual range). Only IP literals and CIDR ranges are accepted. See
`venue/docs/CONFIG.md`, *Trusted proxies*.

## Get the Venue JAR

Download `covia.jar` from the GitHub releases on the server:

```bash
# A specific version (recommended for production — set deliberately when upgrading)
COVIA_VERSION=X.Y.Z
curl -fLo covia.jar https://github.com/covia-ai/covia/releases/download/${COVIA_VERSION}/covia.jar

# Latest stable release
curl -fLo covia.jar https://github.com/covia-ai/covia/releases/download/latest/covia.jar

# Or the latest snapshot (the build the QA venues run)
curl -fLo covia.jar https://github.com/covia-ai/covia/releases/download/latest-snapshot/covia.jar
```

Alternatively, copy a locally-built JAR (`venue/target/covia.jar`) to the server via `scp` or your own object storage bucket.


## Run Covia Venue Jar

To run normally at the CLI:

```
java -jar covia.jar ~/.covia/config.json
```

You can omit the config file to get default behaviour

To run in a separate screen session (recommended for test/dev where you want to do other stuff on the server):

```
screen -S covia-venue
java -jar covia.jar ~/.covia/config.json
```

You can switch then:

- back to the main terminal with `Ctrl+A,Ctrl+D`
- list screens with `screen -ls`
- Go back to Covia venue screen with `screen -x co`
- Terminate the Venue with `Ctrl+C`
- kill current screen with `Ctrl+A,k,y`

### Checks

Check which ports you have listening. Should be 80, 443 for Caddy and 8080 for the Venue server

```
netstat -lntup
```

Check the server page (using your own venue's domain)

```
curl https://venue.example.com/api/v1/status
```

## Admit users at runtime

The built-in `UserAdapter` is the canonical runtime provisioning surface. Its
`v/ops/user/create` operation accepts either a complete external DID or a
venue-managed `username`; see [venue configuration](../venue/docs/CONFIG.md#user-registration-users)
for the identity and authentication-key details.

Operator code running inside the venue process can submit the operation as the
venue itself. Use the ordinary job path so that the administrative action has
a durable job record:

```java
ACell admitted = engine.jobs().invokeOperation(
    "v/ops/user/create",
    Maps.of(Fields.DID, Strings.create("did:key:z6Mk...")),
    engine.venueContext()).awaitResult(5_000);
```

An operator-installed adapter can use the same call. Code given
`engine.venueContext()` acts with venue authority, so only trusted operator
modules should receive it.

A remote provisioning service does not need a separate administration API.
Give it a venue-issued UCAN for `<venueDID>/users` with the `admin/user/create`
ability, then invoke `v/ops/user/create` through the normal REST, MCP, or client
SDK surface. `UserAdapter` checks that delegation at the operation boundary.

For fixed initial accounts, use `users.bootstrap` instead. For a public test
venue where any successfully authenticated DID should be admitted on first
use, set `users.autoCreate` to `true`. Admission policy is venue-specific;
clients should not assume that another venue uses the same policy.

## Concurrent SSE Viewers (sizing)

Job streaming (`GET /api/v1/jobs/{id}/sse`) holds one connection per viewer on
a virtual thread — connections are cheap and do not consume platform threads.
Measured on a developer-class machine (single venue JVM, default heap):

- **500 concurrent viewers** on one job: all connected in ~2s, the initial
  `job-update` frame delivered to all 500, and a single broadcast (job status
  change) reached all 500 in ~2s, zero errors. Platform thread count stayed
  ~85 regardless of connection count; total JVM working set ~400MB.
- Broadcast fan-out is sequential per subscriber (~4ms/client per update) —
  fine for demo-scale audiences on one hot job; thousands of subscribers on a
  rapidly-updating job would stretch update latency linearly.

**Rate limiter interaction.** SSE connects pass through the per-caller token
bucket like any `/api/*` request. All anonymous viewers share the `:public`
bucket, so a thundering herd sheds the overflow with `429 + Retry-After`
(measured: 500 simultaneous anonymous connects on default limits `rps=100,
burst=300` → 316 immediate, 184 shed, and every shed client connected on its
first retry — the whole herd inside 6s). Browser `EventSource` auto-retries,
so shedding is invisible to real viewers. For larger audiences either raise
`rateLimit.burst` on the demo venue, or have viewers authenticate as
self-issued session identities (each gets its own bucket).

**Degradation strategy.** For public demos, pair live streaming with a
recorded-run fallback: a run's complete record (session frames + timeline) is
ordinary lattice data — pin it as a content-addressed asset and replay it
client-side when the venue is unreachable.
