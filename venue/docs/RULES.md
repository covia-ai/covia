# Rules

A rule is a requirement a principal places on a resource of its own: whoever
does `can` to `with` must satisfy it, whatever let the request in, except the
owner acting directly as themselves. A grant adds authority and a token's or
callable's caps narrow it; a rule does neither. It is Covia's form of a Convex
trust monitor on the object, where `nb.gate` is one on a grant and a
callable's gate is one on a function.

Rules and the standard `owner` gate are built. Asking the owner is a design,
and several questions are open: [What is built](#what-is-built) and
[Open questions](#open-questions) say which.

## Why

- **A gate on a grant reaches only whoever relies on that grant.** Another
  covering grant with no gate authorises
  ([UCAN.md](UCAN.md#capability-gates-nbgate--covia216)), and a request with no
  scope relies on no grant at all: an unrestricted agent, an unrestricted
  access token, a delegate under `admin/sudo`. Nothing a resource's owner can
  configure today reaches them.
- **Covia already has requirements that no grant lifts**, each written into
  the operation that needs it: acts only the user in person may do
  (`Engine.inPersonDenial`: exporting an account, reading a secret back,
  answering an approval request, making one's own access token or identity
  token), acts that need a grant naming them even from an unrestricted agent
  (`requireExplicitCapability`: `skill/load`, `tool/load`), and acts that need
  the whole of a principal's authority (`Engine.holdsAuthorityOf`). A fourth,
  how the user proved who they are, is designed in [AUTH.md](AUTH.md) §9.
  These stay checks of their own
  ([Acts that are the owner's alone](#acts-that-are-the-owners-alone)).
- **An application that needs one more has nowhere in Covia to declare it.**

Rules make a requirement an owner adds one thing, declared as data and
checked in one place.

## What the model governs

Covia maintains a trusted execution boundary for anything running within the
grid or its agents: requests, the agents that make them, access tokens,
callables and whatever else reaches a venue through an operation. Rules,
grants and narrowing govern all of that. Outside the boundary it is the
operator's decision what code to run. The application that runs a venue, such
as [Tau](https://github.com/covia-ai/tau), is that code: it can call the
engine and its adapters directly, so nothing here binds it, and what it lets
its own users do through its own interface is its decision
([VENUE_AUTHORITY.md](VENUE_AUTHORITY.md#trusted-code)).

## The model

Every check asks one question: may this request do this action to this
resource? Three lists answer it, and an entry in each is a capability,
`{with, can, nb?}` ([UCAN.md](UCAN.md) §3):

| List | Kept with | Says | Its entries combine |
|------|-----------|------|---------------------|
| Grants | The caller: an agent's `config.caps`, a proof it presents, an admission | What the caller was given | Any covering entry authorises |
| Narrowing | The way in: an access token's caps, a callable's caps, each agent up the chain of controllers | What that way in may be used for | Every one must cover |
| Rules | The resource's owner | What anyone doing this must satisfy, but the owner acting directly | Every covering rule must be satisfied |

A caveat means the same wherever it sits. `nb.url` bounds where a value may be
sent, and `nb.gate` names an operation that decides one use, told
[the same input](UCAN.md#the-gates-input) in all three. "Grants are additive:
nothing subtracts" stays true of grants.

## Decisions

1. **A rule never authorises.** It is consulted only for a request the other
   two lists already allow. A mistake in a rule blocks something; it never
   exposes anything.
2. **Checked at the authorisation seam, for every request.**
   `Engine.authorityCovers` and its throwing forms (`requireAuthority`,
   `requireLocalAccess`) ask the rules (`Engine.ruleDenial`) after authority
   covers, so one check reaches an agent of any caps, an access token of any
   caps, the owner's own included, a callable's call, a delegate under `admin/sudo`,
   another principal presenting a grant, and the venue acting in the owner's
   namespace. No caller classifies itself. Whatever admits a use some other
   way asks the rules itself once it has (`Engine.requireRules`): a call a
   callable's gate admits, a job an access token reaches because it asked for
   it (`AccessControl.canAccessJob`), a skill or tool loaded under a grant
   that must name it (`Engine.requireExplicitAuthority`), and a listing of
   the caller's assets, whose grant check names no resource (`asset:list`).
3. **A rule does not bind its owner acting directly.** A request whose
   authority is the owner, made in person, with nothing narrowing it and
   nothing carrying it (`Engine.actsDirectlyAs`), is not asked the owner's
   rules: they are the owner's own, and whoever sets them is not subject to
   them. Nothing carried it when its route is its own start alone, a direct
   start or a sign-in (`Provenance.isUncarried`). So a request through one of
   the owner's own access tokens is bound, since choosing a token is choosing
   its limits, and so are a callable's call whoever makes it, work a schedule
   fires even when the owner scheduled it, the owner's agents, and anything
   else acting for the owner. A message a channel binding brings is never
   the user in person (`Engine.channelContext`), so it is bound as well. An
   owner can therefore always read, change and remove a rule, and none locks
   them out. Rules a venue places over the users it hosts would bind an owner
   too; they are an open question.
4. **Every rule that applies must be satisfied.** Nothing picks the most
   specific, so adding a rule never loosens anything and the order of rules
   means nothing.
5. **A rule is a capability with at least one caveat.** It is parsed by `Cap`
   and its caveats are checked as a grant's are, its gate run by `JobManager`.
6. **A rule applies to every use that touches its resource** (`Cap.touches`):
   a use of the resource itself, of anything beneath it, and of anything that
   contains it, so that deleting a folder does not go around a rule on a file
   in it. Abilities match the same way: the rule's covers the use's, or the
   use's includes the rule's. A grant covers only downwards; a rule must also
   reach upwards, because it protects and does not permit. An asset's
   metadata is read with `asset/read` or with `crud/read`, so a rule on
   either binds a read made with the other (`Engine.ruleAbilities`). One ability stands in for
   another only where a grant is missing: a rule's refusal is final
   (`RuleRefusedException`).
7. **A rule is on a resource, not on the choice of operation.** Choosing what
   to run (`invoke` on an operation reference) is not access to a namespace,
   and no rule covers it: a rule covers what the operation then does.
8. **Kept in the `rule` adapter's state**, at `:adapters/rule`, as access
   tokens and callables are kept in theirs. No path reaches it, so an agent
   that may write its owner's `o/` or `w/` cannot change a rule.
9. **A rule covers its owner's resources**: paths in the owner's account,
   its agents' included, and a `with` that names another principal's, or
   nothing in an account, is refused. A rule with no `with` is on the whole
   account. Rules on the venue's own `v/` namespace, and rules a venue sets
   over every user it hosts, are open questions.
10. **Each resource has one name for rules** (`Engine.ruleResource`), however
   a request refers to it, and a rule's `with` is kept under that name:

   | Referred to as | Named |
   |----------------|-------|
   | A path, bare or under the owner's DID | `<owner>/<path>` |
   | An asset, as `<hash>`, `a/<hash>` or `<owner>/a/<hash>` | `<owner>/a/<hash>` |
   | What an agent holds under its own DID, `<agentDID>/<path>` | `<owner>/g/<agentId>/<path>` |
   | No resource at all | `<owner>`, the account |

   So a rule on the account, on `g/` or on one agent covers what that agent
   holds under its own DID, its keys included.
11. **A rule's gate runs with the owner's authority**
   (`JobManager.evaluateRuleGate`), as a callable's gate runs with the
   callable's, so it can consult the owner's private records. Its `caller` is
   the principal that acted. It is asked whether or not the use is part of an
   invocation: a read made with no job has no `operation` or `input` to tell
   it, and the rest of its input is the same.
12. **A rule that cannot be evaluated refuses.** A gate that fails, cannot be
    resolved or times out refuses with its reason, and so does a stored rule
    that is malformed. Within a gate's own evaluation no rule's gate runs, so
    a resource whose rule has a gate is refused there, as a gated grant is. A
    question asked before an invocation's input exists
    (`Engine.authorityMayCover`) counts a rule's gate as passing, as it does
    a grant's; the use itself runs it.
13. **Changing a rule needs its owner acting directly.** It needs
    `rule/manage` on the rule and the owner acting directly
    (`Engine.mayChangeRulesOf`), so nothing a rule binds can lift it: not an
    agent of any caps, nor a request through the owner's own access token.
    A rule may cover the rules themselves, as it may anything in the
    account: it binds an agent or a token that reads them, never the owner
    acting directly.
14. **A rule may cover any ability, reading included.** A rule with only
    `nb.url` costs a comparison; one with a gate costs a gate evaluation for
    each use it touches, which is its owner's choice. A use may be checked
    more than once, so a gate must give the same answer each time.
15. **An account that has made no rules behaves as it did.** It holds none.
16. **Covia's own owner-only checks are not rules.** They stay in the
    operations that need them
    ([Acts that are the owner's alone](#acts-that-are-the-owners-alone)). A
    rule is what an owner adds; whether an owner may loosen one of those
    checks, and how, is an [open question](#open-questions).

## Data shapes

### The record

```
rules: { <ownerDID>: { <name>: record } }

record: {
  id:           <random string, fixed at creation>,
  with:         <resource the rule is on>,
  can:          <ability it covers>,
  nb:           { gate?: <operation reference>, args?: <settings for the gate>, url?: <URL prefix> },   // a gate, a url or both
  description?: <string>,
  created:      <milliseconds since the epoch>
}
```

- **The name** is `[a-z0-9-]{1,64}`, unique within the owner's namespace.
- **`with`** may be left out, for a rule on the whole account. It is kept as
  a path in the owner's account, under the resource's one name
  ([Decisions](#decisions), "one name for rules").
- **Bare references bind to the owner's namespace**: `with` and `nb.gate`, as
  an agent's caps and a callable's do. A gate must name an operation the
  owner can read when the rule is set.
- **A gate's settings** are the rule's `nb.args`
  ([below](#a-gates-settings)).

### Abilities

| Ability | On | Permits |
|---------|----|---------|
| `rule/manage` | `x/rule/<name>` | Creating, changing and deleting it |
| `crud/read` | `x/rule`, or `x/rule/<name>` for one | Listing and viewing rules |

### Operations

| Operation | Input | Result | Needs |
|-----------|-------|--------|-------|
| `v/ops/rule/create` | `name`, `with?`, `can`, `nb`, `description?` | the rule's view | `rule/manage`, the owner acting directly |
| `v/ops/rule/update` | `name`, `with?`, `can?`, `nb?`, `description?` | the rule's view | `rule/manage`, the owner acting directly |
| `v/ops/rule/delete` | `name` | `{name, deleted}` | `rule/manage`, the owner acting directly |
| `v/ops/rule/list` | none | `{rules, total}` | `crud/read` on `x/rule` |

In `update`, what is left out stays as it is, and `nb` replaces the caveats
whole. A use already running meets the changed rule at its next action.

### A refusal

A use a rule refuses fails as any capability denial does, naming the ability,
the resource the rule is on and why its caveat refused
(`CapabilityChecker.RULE_REFUSES`). It does not name the rule.

### The view

`x/rule` is the adapter's read-only view for a user: each rule by name,
without its `id`.

## Standard gates

Covia ships the gates most rules need, so that a rule is a matter of settings
and a common requirement cannot be broken by a missing operation. Each is an
ordinary operation told [a gate's input](UCAN.md#the-gates-input), so any of
them serves a rule, a callable or a grant.

| Gate | Passes |
|------|--------|
| `v/ops/callable/gates/anyone` | Every caller |
| `v/ops/callable/gates/callers` | A caller acting for a principal its `callers` lists |
| `v/ops/rule/gates/owner` | A request the owner of the resource makes in person, through an access token of their own, or a caller acting for a principal its `callers` lists |

The owner is the account of the resource being used, the gate input's `with`.
The owner acting directly, with nothing narrowing the request, is bound by no
rule and never reaches a gate ([Decisions](#decisions)), so `owner` decides
for the owner's own access tokens and for everyone else. It takes two
settings:

- **`present`** says what counts as the owner in person. `"person"`, the
  default, is a request whose `authority` is the owner and which the venue
  tells is `inPerson`, as `Engine.inPersonDenial` decides it: that includes
  the owner's own access tokens and the owner's call into a callable of
  their own, and never an agent's call into one. `"direct"` is a request the
  venue tells is `direct`, the owner acting directly as
  `Engine.actsDirectlyAs` decides it. That is the request a rule does not
  bind, so on a rule `"direct"` passes only the callers it lists; on a grant
  or a callable it passes that owner too. The gate reads both from
  [what the venue tells it](UCAN.md#the-gates-input), so it and the venue's
  own checks cannot answer differently.
- **`callers`** lists principals that pass as well, each with whatever acts
  for it ([AUTHORITY.md](AUTHORITY.md#admission)): one of the owner's agents,
  say ([Listing an agent](#listing-an-agent)). It is the principal whose authority
  applies that is compared, so a listed principal calling as the owner through
  `user:sudo` is not passed as itself: it calls directly instead.

A third, letting anyone through whose exact call the owner has approved, is
[a design](#asking-the-owner).

### A gate's settings

A capability gives its gate settings as `nb.args`, an object:

```
{ with: "x/token", can: "admin/token",
  nb: { gate: "v/ops/rule/gates/owner",
        args: { present: "direct", callers: ["did:web:venue.example:u:ann:g:steward"] } } }
```

The gate receives them in its input beneath what the venue tells it, as an
operation's defaults are, so a setting never stands in for `caller`, `with` or
`request`. They are part of the rule, so only what may change the rule changes
them. `args` means the same on a grant's gate. A callable's own gate takes its
settings as operation defaults ([CALLABLES.md](CALLABLES.md#standard-gates)).

## An agent's accepts

An agent's `config.accepts` is its owner's statement of who may talk to it
([UCAN.md](UCAN.md), "Target-side admission"). It does two things, and the
second is a rule:

- A value that names others (`"venue"`, `"anyone"`, a list of principals)
  admits them: they need no grant to ask. That is a grant kept on the
  resource, and it adds to whoever could ask already.
- `"owner"` says the owner alone. It is a rule on that agent for
  `agent/request` and `agent/message`, with the `owner` gate and no callers,
  that the venue reads from the config and asks beside the owner's stored
  rules (`Engine.admissionRule`). So it binds whoever a rule binds: the
  owner's other agents, a callable's call, a delegate and the holder of a
  grant are refused, and the owner in person and the owner's own access
  tokens pass. Like any rule on talking, it refuses a message a channel
  binding brings and work a schedule fires, which are never the owner in
  person, and the agent's own request or message to itself.

Whoever it lets through may lift it, and nobody else: the owner in person,
which a request through an access token of their own is, when that request
may change the agent's config. So nothing it refuses opens what it closed.
Whoever may change the agent's config may still set
`"owner"`, and change everything else, but from anyone else a change that
would replace or clear it is refused: on the agent (`agent:update`), in a session's own
settings (`agent:updateSession`, or `sessionConfig` as a session is created),
and on a fork, which holds its source's state and so stays as closed as its
source unless the source's owner says otherwise (`agent:fork`). Deleting a
closed agent and creating another under its name is not an opening: nothing
of the closed agent is in the new one.

A message to one of an agent's jobs (`job:message`) is a message to that
agent, admitted by `job/message` on the job, so it asks the rules on
`agent/message` for the agent, in the job's session when it has one
(`AAdapter.requireMayMessage`). That holds for a stored rule as for this one.

An agent that states no `accepts` has neither: outsiders need a grant, and the
owner's own agents ask it as far as their caps cover asking. A list that
names the owner's own DID admits what acts for the owner, their agents
included, as a principal's name does everywhere ([AUTHORITY.md](AUTHORITY.md#admission)).

| The owner wants | `accepts` |
|-----------------|-----------|
| Only me | `"owner"` |
| Me and my agents, each as far as its caps go | none |
| Those and others | a list, `"venue"` or `"anyone"` |

A session's own `accepts` stands for the agent's in that session
([AGENT_SESSIONS.md](AGENT_SESSIONS.md#44-session-settings)), so `"owner"`
there closes one session of an open agent, and a list there opens one
session of a closed one. A stored rule on the agent still binds every
session beneath it.

A value that names others does not bind those it leaves out who could ask
already: an agent that accepts `[bob]` still takes its owner's agents and a
grant's holder. Whether a list should close the agent to everyone it does not
name is an open question.

## Listing an agent

A rule that lists an agent, as the `owner` gate's `callers` do, lets through
whatever acts as it: a request through an access token that is the agent, a
call of a callable it issued, and an agent it controls. Making or changing
such a way to act as an agent needs what the operation always needs and
nothing more: a request that holds the agent's authority and the ability
makes a token with that `issuer`, changes, rotates or reads back a token the
agent has, changes a callable it issued, or names it as an agent's
`controller`. Whoever may configure a listed agent chooses what it is asked
to do, and whoever may delete it and create another under its id has an
agent of the same DID, so one the rule still lists.

**Listing an agent trusts whatever the owner lets act as it or configure
it.** In an account with no other rules that is the owner, their
unrestricted agents and access tokens, and anything whose caps cover the
abilities below. An owner who lists an agent for something that matters
says who else may with rules of their own, each listing the same agent,
placed before anything they do not trust holds those abilities:

| Rule on | Ability | Binds |
|---------|---------|-------|
| `x/token` | `admin/token`, `mcp/token` | Making, changing, rotating and reading back access tokens |
| `x/callable` | `callable/manage` | Making and changing callables |
| `g`, or `g/<id>` for one agent | `agent/create`, `agent/fork`, `agent/write` | Creating, copying, configuring and deleting agents |

A rule binds every use of its resource, so these bind tokens, callables and
agents that have nothing to do with the listed agent too; the owner acting
directly is bound by none of them. Whether any of this should hold without
the owner's rules is an [open question](#open-questions).

## While the rule adapter is stopped

An account's rules bind while they are stored. The venue reads them from its
state and not through the `rule` adapter (`Engine.rulesOf`), so they bind
whatever state that adapter is in: running, stopped, failed or refused its
configuration. While it is not running no rule can be changed and its gates
cannot run, so a rule that names one refuses all but the owner acting
directly ([decision 12](#decisions)).

## Acts that are the owner's alone

Some acts are their owner's alone whatever a caller was granted. Each is a
check in the operation that needs it, as it was before rules, and no rule or
grant lifts one:

| Act | Needs |
|-----|-------|
| Changing a rule | The owner acting directly (`Engine.mayChangeRulesOf`) |
| Replacing or clearing an agent's or session's `accepts: "owner"` | The owner in person ([An agent's accepts](#an-agents-accepts)) |
| Making, rotating, changing or reading back an access token that acts as the user | The user in person ([ACCESS_TOKENS.md](ACCESS_TOKENS.md)) |
| Answering an approval request | The user in person |
| Exporting or cloning an account, its sign-in keys, minting its identity token | The user in person |
| Reading a secret back | The user in person, in a direct run |
| Loading a skill or a tool | A grant that names it (`Engine.requireExplicitAuthority`) |

The user in person is as `Engine.inPersonDenial` decides it, which a request
through an access token of their own is; the owner acting directly is as
`Engine.actsDirectlyAs` decides it, which such a request is not. Each
operation's own document says what else it needs.

A user who wants something else to do one of these has two ways, neither a
rule. An access token that acts as the user is the user in person wherever
it is presented: making one is the user's own choice and is not the
recommended way to hand anything to another program, where a token that
acts as one of their agents is ([ACCESS_TOKENS.md](ACCESS_TOKENS.md),
`issuer`). And the application that runs the venue is trusted code
([What the model governs](#what-the-model-governs)): it may do the act for
its user under its own settings.

## Asking the owner

A gate answers yes, or no with a reason. A third answer, that the owner must
approve this call, needs three things Covia does not have:

- an approval request about one exact call, the operation and its input, so
  that an approval is a recorded fact about that call and gives the requester
  nothing it can use again (covia#592);
- a gate that finds that fact, or opens the request when there is none,
  opening one request for one call however often it is asked;
- a call that waits and carries on once the owner answers, or a refusal that
  names the request so the caller can try again.

Until then a gate that needs the owner refuses and says so.

## What is built

| Part | State |
|------|-------|
| [The gate's input](UCAN.md#the-gates-input): `with`, `can`, `destination` and `request`, for gates on grants and callables | Built |
| The `rule` adapter, its record, abilities, operations and view | Built |
| The check at the authorisation seam | Built |
| The `owner` gate, and settings a capability gives its gate (`nb.args`) | Built |
| An agent's or session's `accepts: "owner"` as a rule | Built |
| Asking the owner | Design |

## Open questions

1. Whether an owner may hand one of
   [the acts that are theirs alone](#acts-that-are-the-owners-alone) to a
   named agent, and by what mechanism (covia#848). An earlier build made
   each a rule every account started with, loosened by listing a principal;
   it was taken out before release as more machinery than its use justified.
2. Which of an owner's own requests their rules bind, and which may change
   them: their unrestricted access token, work they scheduled, their call
   into a callable of their own (covia#849).
3. Who may configure or replace an agent that a rule lists, or make another
   way to act as it, when the owner has set no rule on that
   ([Listing an agent](#listing-an-agent); covia#850).
4. Whether an `accepts` that names others should also close the agent to
   everyone it leaves out, the owner's agents and a grant's holder included,
   as `"owner"` does ([An agent's accepts](#an-agents-accepts); covia#851).
5. Rules on the venue's own `v/` namespace, and rules a venue sets over every
   user it hosts (covia#852).
6. Adapters declaring the capabilities their operations ask for, so that
   agents, owners and tests can read them (covia#853).
7. Every guarded act needs one resource and one ability. Answering a request
   has none, and one access token is reached through two (`mcp/token`,
   `admin/token/mcp`) (covia#854).
8. [Asking the owner](#asking-the-owner): the gate, and how a waiting call
   carries on after an approval (covia#855, covia#592).

## Related documents

- [UCAN.md](UCAN.md): capabilities, caveats and the gate's input
- [AUTHORITY.md](AUTHORITY.md): whose authority applies to a request
- [CALLABLES.md](CALLABLES.md): callables and their gates
- [VENUE_AUTHORITY.md](VENUE_AUTHORITY.md): raising authority above a
  principal's base, and the acts that need the user in person
- [AUTH.md](AUTH.md) §9: assurance policy, which becomes a setting of the
  `owner` gate
