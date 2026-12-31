# Asking an agent

When someone other than its owner asks an agent to do something — over A2A or
any other way — who may ask, and with what authority does the agent then act?
[A2A_AGENTS.md](./A2A_AGENTS.md) §"Resolution and authorisation" defers to this
document. For the agent model see [AGENT_SESSIONS.md](./AGENT_SESSIONS.md); for
the capability primitives see [UCAN.md](./UCAN.md).

## Principle

Admission answers one question: who may ask this agent? Whoever is allowed to
ask can ask, through any door. The agent then acts as itself: under its own
name, `<owner>:g:<agentId>`, with its own authority, `config.caps`, deciding
what to do with the request. Nothing narrows or widens that authority
according to who asked.

An LLM agent's reading of a request can be talked round, so `config.caps` is
what the owner offers everyone the agent admits. A bound that depended on the
asker would limit what the agent does without limiting what it knows: one
agent has one memory and one workspace, and serves every pending request and
message in the same cycle. The unit of isolation is the agent, so an owner who
trusts different askers differently gives them different agents, each with its
own state.

## Who may ask

One check serves every door — REST and MCP (`agent:request`, `agent:message`
and the operations built on them), the per-agent A2A endpoint, and chat
bindings. It is the single cross-user gate, `Engine.crossUserAllows`, for
`agent/request` or `agent/message` on `<owner>/g/<agentId>`:

- the **owner**, always;
- a caller the agent's **admission policy**, `config.accepts`, admits:
  `"venue"` (the operator and what acts for it), principal DIDs, each
  admitting what acts for that principal, or `"anyone"`, which includes
  anonymous callers (`Admission`), each as far as the caller's narrowing, such
  as an agent's caps, covers asking ([AUTHORITY.md](./AUTHORITY.md#admission));
- a caller presenting a **UCAN** granting `agent/request` or `agent/message` on
  the agent (over A2A, in `X-Covia-Ucans`).

Every request comes from a principal. A door that identifies callers itself
says which: a chat binding's message comes from the binding's principal when
its allow-list names the sender, and is anonymous otherwise
([CONFIG.md](./CONFIG.md#who-a-chat-message-comes-from)). A binding an agent
set up identifies its senders as that agent, never its owner.

The action requires `agent/request` or `agent/message` on the target. A
bound A2A endpoint or chat binding does not additionally require `invoke`.
An anonymous caller asks as the venue's public principal when public access
is enabled; the target's `accepts: "anyone"` grants admission even without an
invocation grant in `auth.public.caps`. Generic `/invoke` and `/run` calls
additionally need `invoke` on their operation reference
([CONFIG.md](./CONFIG.md#a2a-protocol)).

An admission policy is part of the agent's config, so whoever may create or
configure the agent (`agent/create`, `agent/write`) sets it, with its owner's
authority ([UCAN.md](./UCAN.md) §5.4).

`a2a: {public: true}` publishes the agent's card and admits nobody. An older
config with `a2a.caps` on a public agent reads as `accepts: "anyone"`
(`Admission.policy`); `a2a.caps` bounds nothing. Beside an `accepts` that says
otherwise it would silently override the owner's policy, so create and update
refuse that config (`Admission.configProblem`).

## What the agent does then

- **The request is the asker's.** It is the asker's own Job, recorded under
  the asker's name — the venue's public principal for an anonymous caller. The
  asker follows and cancels it under their own authority; they reach nothing
  else of the owner's. The per-agent A2A endpoint's task calls answer only for
  the asker's own tasks submitted to that agent, and refuse every other id
  alike, so the endpoint is no oracle for other jobs; the owner reaches its
  other jobs on the front door.
- **The agent serves it as itself.** The run is the agent sub-principal,
  exactly as for a request from the owner: its tool calls are bounded by
  `config.caps`, and its harness acts with its controller's authority
  (UCAN.md §5.4). An external agent's backend is its harness's work, so
  whoever the agent admits reaches that backend.
- **The agent knows who asked, and how.** The task records the asker as its
  caller, and the request's route: where it started and each handover, such
  as a sign-in, one of the asker's access tokens, a channel binding or a callable
  ([AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §1.2). Both are taken from the
  request context, beside the request and never from it, so nothing a caller
  sends can pose as either.
- **A session belongs to who started it.** Admission decides who may ask the
  agent; a session's `parties` decide who may add to it. A caller who names a
  session (`sessionId`, or A2A `contextId`) must act for one of its parties,
  the agent's owner or controller, or the agent itself, as admission means
  acting for (so a party's own agents may); anyone else is told the
  session is unknown, as for one that does not exist, so a session id is not a
  credential (security#52). A session's own `accepts`, set by whoever may
  reconfigure the agent, stands for the agent's within that session: whoever
  it admits may ask the agent there, `contextId` continuations over A2A
  included, and add to the session, in place of its parties; over A2A it may
  also follow the tasks it started there
  ([AGENT_SESSIONS.md](./AGENT_SESSIONS.md#44-session-settings)). A channel binding names the session it keeps for a
  conversation itself, so every sender it admits to that conversation may add
  to it. Each turn records who sent it, and the agent's context shows that
  whenever the sender changes
  ([AGENT_SESSIONS.md](./AGENT_SESSIONS.md#2-core-abstraction-session)).

Every anonymous caller is the one public principal, so they share its jobs:
what any of them may do with an anonymous task is what the operator's public
scope allows. With the default scope, whoever names a task by its id reads it,
and none can be listed ([JOBS.md](JOBS.md#job-abilities-and-lattice-crud)).
