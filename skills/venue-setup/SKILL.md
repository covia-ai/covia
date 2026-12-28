---
name: venue-setup
description: Set up and run a Covia venue — locally for development, on a VM for testing, or containerised for production. Covers build, config, deployment, and troubleshooting.
argument-hint: "<local|vm|docker|config>"
---

# Venue Setup

Set up a Covia venue for development, testing, or production.

## Prerequisites

| Requirement | Version | Purpose |
|-------------|---------|---------|
| Java JDK | 21.0.13.1+, 25.0.5.1+ or 27.0.1.1+ | Building and running (older updates have CVE-2026-114938 on x64, and 25 before 25.0.3 fires timeouts late, JDK-8370887) |
| Maven | 3.7+ | Build tool |
| Git | Any | Source control |

Convex comes from Maven Central when `convex.version` in the root `pom.xml` is a
release. While it is a `-SNAPSHOT`, run `.github/scripts/install-convex.sh` before
building: it builds the pinned commit, so no Convex checkout is needed.

## Commands

### `local` — Local Development Setup

For running a venue on your dev machine.

**Build:**
```bash
cd covia
mvn clean install -DskipTests
```

**Run (default config):**
```bash
java -jar venue/target/covia.jar
```

**Run (custom config):**
```bash
java -jar venue/target/covia.jar config.json
```

Two checked-in patterns ship with the repo:

| Config | Purpose | Store | Persists across restarts? |
|--------|---------|-------|---------------------------|
| `local-dev.json` (committed) | Quick throwaway venue for smoke tests / CI | `temp` Etch (default) | No — DID, agents, secrets all wiped on exit |
| `dev/local.json` (gitignored under `/dev/`) | Personal long-running dev venue | Persistent Etch at `dev/venue.etch` | Yes — stable DID via `dev/venue.key`; agents and secrets survive restarts |

For the persistent pattern, drop a config like this in `dev/local.json`:
```json
{
  "venues": [
    {
      "name": "Local Covia Venue",
      "hostname": "localhost",
      "store": "dev/venue.etch",
      "users": { "autoCreate": true },
      "mcp": {},
      "webdav": { "enabled": true }
    }
  ]
}
```

`users.autoCreate: true` lets a fresh browser or client device key register on
first authenticated use. Enable it only for local or deliberately open test
venues; keep the production default (`false`) for private and stable venues.

The venue auto-creates `dev/venue.etch` and `dev/venue.key` on first launch. Delete both together for a clean reset; deleting only `venue.key` leaves the etch encrypted under a now-lost identity.

The venue starts on port **8080** by default. Verify with:
```bash
curl http://localhost:8080/
```

**MCP connection** — add to Claude Code or Claude Desktop MCP settings:
```json
{
  "mcpServers": {
    "local-covia-venue": {
      "url": "http://localhost:8080/mcp"
    }
  }
}
```

### `vm` — VM/Server Deployment

For a persistent test or staging venue on a Linux VM.

**System setup (Ubuntu):**
```bash
sudo apt update
sudo apt-get install -y openjdk-25-jdk caddy screen
java -version   # must be 25.0.5.1 or later (CVE-2026-114938), or 21.0.13.1 or later for openjdk-21-jdk
```

**Upload the JAR** (from build machine):
```bash
# Via scp
scp venue/target/covia.jar user@vm-host:~/covia.jar

# Or via cloud storage (e.g. GCloud)
gsutil cp venue/target/covia.jar gs://your-bucket/covia.jar
```

**Config file** — create `~/.covia/config.json`:
```json
{
  "venues": [
    {
      "name": "My Venue",
      "did": "did:web:venue.example.com",
      "hostname": "venue.example.com",
      "port": 8080,
      "mcp": { "enabled": true },
      "adapters": {}
    }
  ]
}
```

**Caddy reverse proxy** — create `/etc/caddy/Caddyfile`:
```
venue.example.com {
  reverse_proxy :8080
}
```

```bash
sudo systemctl start caddy
```

**Run in screen** (persists after SSH disconnect):
```bash
screen -S covia
java -jar ~/covia.jar ~/.covia/config.json
# Ctrl+A, D to detach
# screen -x covia to reattach
```

**Health check:**
```bash
curl https://venue.example.com/
```

### `docker` — Containerised Deployment

For production or cloud deployment.

**Build image:**
```bash
mvn clean install -DskipTests
docker build -t covia:latest .
```

**Run locally:**
```bash
docker run -p 8080:8080 covia:latest
```

**Run with config:**
```bash
docker run -p 8080:8080 -v /path/to/config.json:/app/config.json covia:latest config.json
```

**Container details:**
- Base image: Eclipse Temurin 25 JRE (Alpine)
- Non-root user: `appuser` (UID 1001)
- Health check: `curl http://localhost:8080/` every 30s
- JVM: G1GC, 75% max RAM, container-aware

**Cloud deployment** — push the image to any container registry and deploy. Example with Google Cloud Run:
```bash
docker tag covia:latest gcr.io/PROJECT_ID/covia:latest
docker push gcr.io/PROJECT_ID/covia:latest
gcloud run deploy covia \
  --image gcr.io/PROJECT_ID/covia:latest \
  --platform managed \
  --memory 1Gi \
  --cpu 1 \
  --min-instances 0 \
  --max-instances 10
```

Adapt for other platforms (AWS ECS, Azure Container Instances, fly.io, etc.) as needed — the image is a standard OCI container.

### `config` — Configuration Reference

**Config file structure** (`config.json`):
```json
{
  "venues": [
    {
      "name": "Venue Name",
      "did": "did:web:hostname",
      "hostname": "hostname",
      "port": 8080,
      "mcp": {
        "enabled": true
      },
      "auth": {
        "publicAccess": true
      },
      "adapters": {}
    }
  ]
}
```

**Key settings:**
| Field | Default | Purpose |
|-------|---------|---------|
| `port` | 8080 | HTTP listen port |
| `mcp.enabled` | true | Enable MCP endpoint at `/mcp` |
| `auth.publicAccess` | true | Allow unauthenticated access (dev only) |
| `did` | auto-generated | Venue's decentralised identifier |
| `hostname` | localhost | Public hostname for DID resolution |
| `store` | `temp` | Lattice store: `temp` (ephemeral, deleted on exit), `memory` (in-memory), or a file path for a persistent Etch store |
| `seed` | auto-generated | Ed25519 hex seed for stable venue identity. With a persistent `store` and no explicit seed, one is generated and saved to `venue.key` next to the store file |
| `secrets` | none | Bootstrap map `{<userKey>: {<name>: <value>}}` written into the encrypted per-user secret stores at startup. `userKey` is `"venue"` (venue's own DID), `"public"` (`<venueDID>:public`), or a literal DID. Overwrites existing values for the listed names; never commit real secrets — use a gitignored config |

**Multiple venues** — run several on one host with different ports:
```json
{
  "venues": [
    { "name": "Venue A", "port": 8080 },
    { "name": "Venue B", "port": 8081 }
  ]
}
```

## Troubleshooting

| Issue | Cause | Fix |
|-------|-------|-----|
| `Cannot start agent` | `config.operation` is a map, not a string | Use plain string: `"v/ops/llmagent/chat"` |
| MCP tool name rejected | Colons in tool names | Rebuild venue (fix in MCP.java sanitises names) |
| `Job not found` | Wrong job ID format | Use the ID from `agent_request` response |
| Agent SLEEPING but not running | No pending tasks or messages | Use `agent_request` (not `agent_message`) to submit work |
| `agent_request` refused: the agent does not take tasks | Its config does not set `acceptTasks` | `agent_update` its config with `acceptTasks: true`, or chat with it instead |
| LLM call fails | Missing API key | Run `secret_set name=OPENAI_API_KEY value=<key>` |
| Port in use | Another process on 8080 | Check with `netstat -lntup` or change port in config |
