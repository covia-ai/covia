---
name: ucan
description: Issue and manage UCAN capability tokens — delegate access to workspace, agents, secrets, and operations. Use for demonstrating or configuring Covia's authorisation model.
argument-hint: "<issue|verify|explain>"
---

# UCAN Capability Management

**Prerequisite:** The venue must be running and connected as an MCP server (`http://localhost:8080/mcp`). If MCP tools are not available, tell the user to run `/venue-setup local` first.

Manage capability-based authorisation on a Covia venue using UCAN tokens.

## Concepts

**UCAN** (User Controlled Authorization Networks) — decentralised capability tokens. No central auth server; capabilities are cryptographically signed and verifiable by any party.

**Key fields:**
- **iss** (issuer) — who grants the capability (signs the token)
- **aud** (audience) — who receives the capability
- **att** (attenuations) — array of `{with, can}` pairs defining what's allowed
- **exp** (expiry) — Unix timestamp when the token expires
- **prf** (proofs) — the grants the issuer passes on; empty for a root

## Resources (the `with` field)

Resources are DID URL paths into a user's namespace:

| Resource Pattern | Scope |
|-----------------|-------|
| `did:key:z.../w/` | Entire workspace |
| `did:key:z.../w/projects/foo` | Specific workspace key |
| `did:key:z.../g/Alice` | Specific agent |
| `did:key:z.../s/API_KEY` | Specific secret |
| `did:key:z.../outbound` | Outbound requests; bind the destination with `nb.url` |
| `did:key:z.../o/my-op` | Specific operation |

## Abilities (the `can` field)

| Ability | Scope |
|---------|-------|
| `*` | Full delegation |
| `crud/read` | Read data |
| `crud/write` | Write data; creating a key or file also needs it on the map or directory that holds it |
| `crud/delete` | Delete data |
| `invoke` | Look up and run an arbitrary operation at the granted location; resource authority remains separate |
| `agent/message` | Send messages to an agent |
| `outbound/http` | HTTP sends; narrow with method leaves such as `outbound/http/get` and `nb.url` |
| `outbound/websocket` | Open WebSockets and send on them; narrow with `nb.url`, a `wss` or `ws` address |
| `admin/outbound/bypass` | Bypass the address guard on `<venueDID>/outbound`; grants no ordinary HTTP authority |
| `secret/use` | Use a secret in an operation without seeing it |
| `secret/extract` | Reveal a secret value (direct owner call only) |

## Commands

### `issue` — Issue a capability token

Ask the user for:
1. **Audience** — who should receive the capability (their DID)
2. **Resource** — what path to grant access to
3. **Ability** — what they can do (read, write, invoke, etc.)
4. **Expiry** — when the token should expire

Then:
```
ucan_issue
  aud: "<audience-DID>"
  att: [{ "with": "<resource-DID-URL>", "can": "<ability>" }]
  exp: <unix-timestamp>
```

Returns a signed UCAN token that the audience can present with future requests. The venue signs it, and it is valid at this venue only; it covers what the caller may grant (its own resources, those of an identity it signs in as, its agents', or another's under a presented `grant/<can>` right), and no more than the caller holds. With `key`, a key from a keyring signs it instead, valid anywhere.

### `verify` — Verify and explain a token

Given a UCAN (JWT string or token map), diagnose it against this venue's trust policy:

```
ucan_verify
  token: "<jwt>"
  with: "<resource>"        # optional — together with can:
  can: "crud/read"          # asks "would this authorise the request here?"
  aud: "<audience-DID>"     # optional — defaults to the caller
```

Reports validity (with a diagnosable reason when invalid — expired, bad signature, unparseable), issuer/audience, delegation chain depth and root issuer, and a per-capability root-authority verdict: `owner` (an identity root — signed by the resource owner or an identity that signs in as it), `venue` (this venue's grant, valid here only), or `refused`. Use it whenever a token is rejected and the enforcement error isn't enough.

### `explain` — Explain the UCAN model

Walk through how Covia's authorisation works:

1. **No central auth server** — capabilities are cryptographically signed tokens
2. **Attenuated delegation** — Alice can grant Bob read access to her workspace; Bob can further delegate a subset to Carol, but never more than he has
3. **Verifiable by anyone** — tokens are self-contained; any venue can verify the chain
4. **Per-request** — tokens travel with each request in the `ucans` field
5. **Content-addressed** — tokens are stored as lattice values with CAD3 hashes, making them tamper-proof

## Example: Delegate Workspace Read Access

```
# Alice issues a token granting Bob read access to her shared folder
ucan_issue
  aud: "did:key:zBob..."
  att: [{ "with": "did:key:zAlice.../w/shared/", "can": "crud/read" }]
  exp: 1735689600

# Bob presents the token when reading Alice's data
# (via REST API ucans field or agent proof context)
```

## Example: Lend a Secret for One API

```
# Alice lets Bob call one API with her key for an hour, without seeing it
ucan_issue
  aud: "did:key:zBob..."
  att: [{ "with": "s/FOO", "can": "secret/use",
          "nb": { "url": "https://safe.com/api" } }]
  exp: <now + 3600>

# Bob names it as did:key:zAlice.../s/FOO in apiKey, bearerSecret or
# secretHeaders; the venue sends it only to urls under the nb.url prefix
```

## Example: Pass On a Grant This Venue Holds

```
# Venue B granted this venue read on B's shared folder (b-grant is that JWT).
# Called as the venue itself, pass part of it on to Alice:
ucan_issue
  aud: "did:key:zAlice..."
  att: [{ "with": "did:web:b.example/w/shared/reports/", "can": "crud/read" }]
  exp: <no later than b-grant's exp>
  prf: ["<b-grant>"]

# Alice presents the token at B, directly or through this venue with
# authenticateAs: "caller"; B checks the chain back to its own grant.
# Only the venue itself may supply prf; any other caller is refused.
```

## Solo Demo (No Second User)

If demoing alone without a second DID, you can still show the flow:

1. **Issue a self-referencing token** — use the venue's own DID as audience. Query the venue DID first:
   ```
   covia_read  path=venue/did  → returns the venue DID
   ucan_issue
     aud: "<venue-DID>"
     att: [{ "with": "<your-DID>/w/demo-data", "can": "crud/read" }]
     exp: <1 hour from now>
   ```

2. **Explain the model** — use the `explain` command to walk through the concepts. The token itself demonstrates the structure even without a real second party.

3. **Show the token contents** — UCANs are self-describing. Display the issued token and walk through the fields (issuer, audience, attenuations, expiry, signature).
