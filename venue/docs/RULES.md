# Rules (design)

A rule is a requirement a principal places on a resource of its own: whoever
does `can` to `with` must satisfy it, whatever let the request in. A grant adds
authority and a token's or callable's caps narrow it; a rule does neither. It
is Covia's form of a Convex trust monitor on the object, where `nb.gate` is one
on a grant and a callable's gate is one on a function.

This is a design. [What is built](#what-is-built) says which parts this build
has.

## Why

- **A gate on a grant reaches only whoever relies on that grant.** Another
  covering grant with no gate authorises
  ([UCAN.md](UCAN.md#capability-gates-nbgate--covia216)), and a request with no
  scope relies on no grant at all: the owner, an unrestricted agent, an
  unrestricted access token, a delegate under `admin/sudo`. Nothing a
  resource's owner can configure today reaches them.
- **Covia already has requirements that no grant lifts**, each written into
  the operation that needs it: acts only the user in person may do
  (`Engine.inPersonDenial`: exporting an account, reading a secret back,
  answering an approval request, making one's own access token or identity
  token), acts that need a grant naming them even from an unrestricted agent
  (`requireExplicitCapability`: `skill/load`, `tool/load`), and acts that need
  the whole of a principal's authority (`Engine.holdsAuthorityOf`). A fourth,
  how the user proved who they are, is designed in [AUTH.md](AUTH.md) §9. An
  owner can neither see these as data nor change them, so a user who wants an
  agent to answer approval requests cannot have it.
- **An application that needs one more has nowhere in Covia to declare it.**

Rules make the requirement one thing, declared as data and checked in one
place, and the fixed checks become the rules an account starts with.

## The model

Every check asks one question: may this request do this action to this
resource? Three lists answer it, and an entry in each is a capability,
`{with, can, nb?}` ([UCAN.md](UCAN.md) §3):

| List | Kept with | Says | Its entries combine |
|------|-----------|------|---------------------|
| Grants | The caller: an agent's `config.caps`, a proof it presents, an admission | What the caller was given | Any covering entry authorises |
| Narrowing | The way in: an access token's caps, a callable's caps, each agent up the chain of controllers | What that way in may be used for | Every one must cover |
| Rules | The resource's owner | What anyone doing this must satisfy | Every covering rule must be satisfied |

A caveat means the same wherever it sits. `nb.url` bounds where a value may be
sent, and `nb.gate` names an operation that decides one use, told
[the same input](UCAN.md#the-gates-input) in all three. "Grants are additive:
nothing subtracts" stays true of grants.

## Decisions

1. **A rule never authorises.** It is consulted only for a request the other
   two lists already allow. A mistake in a rule blocks something; it never
   exposes anything.
2. **Checked at the authorisation seam, for every request.**
   `Engine.authorityCovers` and its throwing forms ask the rules after
   authority covers, so one check reaches the owner, an agent of any caps, an
   access token of any caps, a callable's call, a delegate under `admin/sudo`,
   another principal presenting a grant, and the venue acting in the owner's
   namespace. No caller classifies itself.
3. **Every covering rule applies.** Nothing picks the most specific, so adding
   a rule never loosens anything and the order of rules means nothing.
4. **A rule is a capability with at least one caveat.** It is parsed by `Cap`,
   matched by `Caps` and its gate is run by `JobManager`, as a grant's is.
   `with` and `can` match as they do in a grant: a path covers what is beneath
   it and an ability covers its sub-abilities.
5. **Kept in the `rule` adapter's state**, at `:adapters/rule`, as access
   tokens and callables are kept in theirs. No path reaches it, so an agent
   that may write its owner's `o/` or `w/` cannot change a rule.
6. **A rule covers its owner's resources**: paths in the owner's namespace,
   its agents' included. The venue's rules cover the venue's resources. Rules
   a venue sets over every user it hosts are an open question.
7. **A rule's gate runs with the owner's authority**, as a callable's gate
   runs with the callable's, so it can consult the owner's private records.
   Its `caller` is the principal that acted.
8. **A rule that cannot be evaluated refuses.** A gate that fails, cannot be
   resolved or times out refuses with its reason. Within a gate's own
   evaluation no rule's gate runs, so a resource whose rule has a gate is
   refused there, as a gated grant is. A question asked before an
   invocation's input exists (`Engine.authorityMayCover`) counts a rule's gate
   as passing, as it does a grant's; the use itself runs it.
9. **Changing a rule is an act rules cover.** It needs `rule/manage`, and an
   account starts with the rule that only the user present in person, through
   no access token or callable, may do it. A user who trusts an agent with
   their rules changes that rule.
10. **A rule may cover any ability, reading included.** A rule with only
    `nb.url` costs a comparison; one with a gate costs a gate evaluation for
    each use it covers, which is its owner's choice.

## Data shapes

### The record

```
rules: { <ownerDID>: { <name>: record } }

record: {
  id:           <random string, fixed at creation>,
  with:         <resource the rule is on>,
  can:          <ability it covers>,
  nb:           { gate?: <operation reference>, url?: <URL prefix> },   // at least one
  description?: <string>,
  created:      <milliseconds since the epoch>
}
```

- **The name** is `[a-z0-9-]{1,64}`, unique within the owner's namespace.
- **Bare references bind to the owner's namespace**: `with` and `nb.gate`, as
  an agent's caps and a callable's do.
- **A gate's settings** are operation defaults, as for a callable's gate
  ([CALLABLES.md](CALLABLES.md#standard-gates)): the owner stores an operation
  whose defaults hold them and names that as the gate, by `a/<hash>` to keep
  them fixed.

### Abilities

| Ability | On | Permits |
|---------|----|---------|
| `rule/manage` | `x/rule/<name>` | Creating, changing and deleting it |
| `crud/read` | `x/rule`, or `x/rule/<name>` for one | Listing and viewing rules |

### Operations

| Operation | Input | Result | Needs |
|-----------|-------|--------|-------|
| `v/ops/rule/create` | `name`, `with`, `can`, `nb`, `description?` | the rule's view | `rule/manage` |
| `v/ops/rule/update` | `name`, `with?`, `can?`, `nb?`, `description?` | the rule's view | `rule/manage` |
| `v/ops/rule/delete` | `name` | `{name, deleted}` | `rule/manage` |
| `v/ops/rule/list` | none | `{rules, total}` | `crud/read` on `x/rule` |

### The view

`x/rule` is the adapter's read-only view for a user: each rule by name,
without its `id`.

## Standard gates

Covia ships the gates most rules need, so that a rule is a matter of settings
and a common requirement cannot be broken by a missing operation. They are
the callable gates ([CALLABLES.md](CALLABLES.md#standard-gates)) with one
added, and they serve rules, callables and grants alike.

| Gate | Passes |
|------|--------|
| `anyone` | Every caller |
| `callers` | A caller acting for a principal its `callers` lists |
| `owner` | The owner of the resource present in person; a caller acting for a principal its `callers` lists; or, when `ask` is set, anyone whose exact call the owner has approved |

`owner` takes `present`, which says what counts as the owner in person:
`"person"`, a request whose `authority` and `origin` are the owner, which is
what `Engine.inPersonDenial` asks today and includes the owner's own access
tokens; or `"direct"`, the same with nothing narrowing it, so no access token.

## Rules an account starts with

Each fixed check becomes a rule a new account holds, with the same effect as
today, and an account that changes none of them behaves as it does now. The
table is the starting point for that work, not its result.

| Today, in code | As a rule |
|----------------|-----------|
| Only the user in person answers their approval requests | `owner`, `present: "person"`, on answering a request, which has no ability of its own yet |
| Only the user in person makes, rotates or reads the bearer of their own access token | `owner`, `present: "person"`, on `admin/token` at `x/token` |
| Only the user in person exports or clones their account, or mints their identity token | `owner`, `present: "person"`, on each |
| Only the user in person reads a secret back | `owner`, `present: "person"`, on `secret/extract` at `s/` |
| Only a grant that names it loads a skill or a tool | A gate that passes a caller whose own caps name the act |
| Only the user present, through no token, changes a rule | `owner`, `present: "direct"`, on `rule/manage` at `x/rule` |

Which of these an owner may loosen, and whether any stays fixed for everyone,
is an open question. Reading a secret back and exporting an account are the
candidates for staying fixed.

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
| The `rule` adapter, its record, abilities, operations and view | Design |
| The check at the authorisation seam | Design |
| The `owner` gate, and one home for the standard gates | Design |
| Rules an account starts with, replacing the fixed checks | Design |
| Asking the owner | Design |

## Open questions

1. Which fixed checks an owner may loosen, and whether any stays fixed.
2. Rules a venue sets over every user it hosts.
3. How a waiting call carries on after an approval.
4. A rule whose gate is broken blocks its resource for everyone, its owner
   included. The rule on changing rules must therefore use a gate the venue
   ships, and an operator needs a way to clear a rule for a user who is locked
   out.
5. Every guarded act needs one resource and one ability. Answering a request
   has none, and one access token is reached through two
   (`mcp/token`, `admin/token/mcp`).

## Related documents

- [UCAN.md](UCAN.md): capabilities, caveats and the gate's input
- [AUTHORITY.md](AUTHORITY.md): whose authority applies to a request
- [CALLABLES.md](CALLABLES.md): callables and their gates
- [VENUE_AUTHORITY.md](VENUE_AUTHORITY.md): raising authority above a
  principal's base, and the acts that need the user in person today
- [AUTH.md](AUTH.md) §9: assurance policy, which becomes a setting of the
  `owner` gate
