# Private identity notes

The `identity` adapter lets an owner describe a named access token or an agent
in their own account and give their local agents guidance about it. Both
fields are optional owner-written text. They grant no permissions, establish
no identity and change no access decisions.

For example, a [Tau](https://github.com/covia-ai/tau) room post can identify
Mike's token labelled `codex`. Mike could describe it as the key he gave to
his development assistant. That describes his intention. Anyone holding the
key could have posted. A member, an envoy and a token with matching names
remain separate.

## Look up one subject

Call `v/ops/identity/get` (`identity_get`) with exactly one of these selectors.

| Input | Result |
|---|---|
| `{"token":"codex"}` | `owner`, `token`, `issuer` and `fingerprint` for the current token |
| `{"agentId":"reviewer"}` | `owner` and `agentId` for the current agent |

The result also contains `description` and `handlingInstructions` when set.
The token issuer is the principal whose authority the token uses. The owner
is the account that wrote the notes. No bearer, raw token id or key is returned.

To look up the token behind an action, supply its public `fingerprint` as well
as its token name. For a room post use the name in `via`. A different
fingerprint is a conflict. A deleted subject is missing. In either case stop.
Looking up the name alone would give guidance for whoever has that name now.
An older post with only a label cannot establish that link.

## Edit or clear

Only the owner acting directly may call `v/ops/identity/set` (`identity_set`).
Use the same selector. Token edits require the fingerprint from the lookup.
The following example shows the two text fields on an agent.

```json
{
  "agentId": "reviewer",
  "description": "My local code reviewer for the release room.",
  "handlingInstructions": "Discuss test results. Ask me before sharing unpublished plans."
}
```

Each call replaces **both** fields. Omit a field or pass an empty string to
clear it. Each field holds up to 8192 UTF-8 bytes. The result identifies the
subject as above and omits the private text. A malformed request, a missing
subject or a mismatched fingerprint leaves the current notes unchanged.

## Who may read

The owner acting directly can read either kind. To let a local agent read
notes, grant invocation of `v/ops/identity/get` and `identity/read` on the
chosen resource in the owner's account. To let it look up one token, use

```json
[
  {"with":"v/ops/identity/get","can":"invoke"},
  {"with":"x/identity/token/codex","can":"identity/read"}
]
```

For an agent use `x/identity/agent/<id>`. Normal capability coverage applies,
including unrestricted authority. Grants follow those resource names.
The caller must itself be a running local agent acting for the owner in its
own execution. A named bearer, callable, public request, channel binding,
external agent or another account cannot read or edit notes through these
operations. A room invitation gives no access to them.

These paths are permission targets only. There is no lattice view or bulk
listing. Token summaries, agent records, discovery, posts and notifications
carry no note text. The venue redacts both fields and the token name in the
stored input and output of these jobs, even if someone supplied a key by
mistake. Read the immediate result. An authorised agent that
requests the notes can see the text in its tool result, so consider its
model, transcripts and other tools when granting access. Keep credentials
in the secret store. Nothing automatically adds these notes to a prompt.

## Lifetime

- [Token](ACCESS_TOKENS.md) notes follow the token through bearer rotation
  and expiry. Expiry still prevents use of the key. Deleting the token removes
  its notes. Reusing its name starts with empty notes and a new fingerprint.
- Deleting an agent clears its notes. A fork or a new agent at the same id
  starts without them. Agent lookups and edits address the current local
  record by id. They cannot verify a historical agent instance.
- Deleting the account removes its notes. No notes are created by an upgrade.
