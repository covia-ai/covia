# Errors

How the venue raises, types and reports failures. Each surface's own contract
(REST statuses, MCP and A2A error shapes, job records) lives in that surface's
document; this one covers what they share.

## Expected failures and faults

An **expected failure** is one a caller can cause or act on: bad input, a
missing thing, a refusal, a dependency that is down. It reaches the caller as a
`covia.exception.CoviaException` subtype whose message says what failed, why,
and what the caller can do, in words a person or a model can act on, with no
class names. The wording is a constant on the class that owns it, and tests
assert the constant, never the wording.

A **fault** is a failure in code the request ran that the caller cannot fix.
It reaches the caller as a `FaultException`, a scope's report of the fault in
its code, and every surface answers it as a server failure.

An **integrity failure** is data the venue keeps for itself failing its
integrity check, such as a secret it sealed that no longer opens. Only a bug,
damage to the store, tampering or a misconfigured venue key explains it, so
the caller did not cause it. It reaches the caller as an `IntegrityException`
whose message says which data failed and how its owner can replace it, and
every surface answers it as a server failure, as it does a fault
(`CoviaException.isVenueFailure`).

A `CoviaException`'s message is always written for the caller:
`CoviaException.reasonOf` returns it, and anything else has no reason to give.

## Scopes

A failure is reported by the scope it happens in. Each scope catches what
escapes its own code. A Covia exception with a reason passes through
unchanged. Anything else (a JDK exception, a library exception, an `Error`) is
an unexpected failure of that scope. The scope logs it once, at ERROR with its
stack, and reports it as its own failure (`FaultException.within`): what
failed, then `unexpected <ClassName> in <owner>`, naming whose code it was.
The caller never sees the exception's message, since a library's text may
carry a remote's response body or a credential. Outer scopes pass the report on
unchanged and do not log it again.

| Scope | Where it is caught | The report |
|---|---|---|
| An adapter running an operation | Where the operation's outcome becomes its Job's: `Job.fail(Throwable)` through `Job.report`, from `AAdapter.invoke`, `settleJob`, `JobManager.start` and the adapters that run their own Jobs | `Operation <op> failed: unexpected <ClassName> in adapter <name>`, where `<op>` is the operation as the caller referred to it |
| An adapter taking a message for a running Job | `JobManager` message delivery | `Message delivery to job <id> failed: unexpected <ClassName> in adapter <name>` |
| An adapter being configured | Where the Engine offers it a configuration: start-up, enable, restart, module load, `venue:adapter/configure` and the revert of a change it refused | `Configuring adapter <name> failed: unexpected <ClassName> in adapter <name>` |
| An adapter being started or stopped | Where the Engine starts it at launch, enable, restart or after a failed replacement, and stops it for a restart | `Starting adapter <name> failed` or `Stopping adapter <name> failed: unexpected <ClassName> in adapter <name>`; the adapter is left failed ([ADAPTERS.md](ADAPTERS.md#an-adapter-that-is-not-running)) |
| An agent's transition | `CycleRecord.Failure.of`, in the adapter running it | `Transition failed: unexpected <ClassName> in adapter <name>` |
| An agent's tool call (finding the tool, parsing arguments, built-in tools) | `AbstractLLMAdapter.toolFailure` | `Tool <name> failed: unexpected <ClassName> in the venue`; a goal-tree subgoal names its adapter |
| A venue request (REST, MCP, A2A, other HTTP routes) | The route's catch and the server's catch-all | `Request <method> <path> (id <request id>) failed: unexpected <ClassName> in the venue`; MCP and A2A name the tool call, method or stream |
| The venue's own work around an operation (starting its Job, checking or recording its output) | `JobManager`, `VenueJob`, `AAdapter.completeFromJobFuture` | `Starting the job`, `Checking the operation's output` or `Recording the operation's outcome failed: unexpected <ClassName> in the venue` |

So an adapter that throws `IllegalArgumentException` for input it rejects fails
its operation as the adapter's fault, not the caller's: the caller is told the
operation failed in that adapter, and the adapter's author fixes it by throwing
`InvalidInputException` ([ADAPTERS.md](ADAPTERS.md#writing-an-adapter)).

A scope that states the cause after its own words for what failed ("Agent
create failed: …") uses `AAdapter.describeFailure`, which gives a reason or
`unexpected <ClassName> in adapter <name>` and logs the latter. A scope that
logs the failure itself, such as a bot's handler, describes it with
`FaultException.describe`, which does not log.

A fault a scope finds rather than catches, such as an operation's output that
breaks its declared schema under strict output validation, is a
`FaultException` with the scope's own message.

A surface's answer depends on the situation its contract describes, not on the
exception's type. The type decides only whether the caller sees an expected
failure's reason or a fault's report.

## Messages

A message is written for the caller. It says what failed in the venue's words,
and may follow that with a remote's own error message, marked as the remote's.
The venue's words never carry a credential, a secret value, another principal's
data, a URL that may carry a credential, or a stack trace. A job, task or
session id in the venue's words is written as JSON shows it, `0x…`. A failure from a
remote service says what failed and its status; the response stays on the
exception (`ResponseException.response`) for code that needs it. A remote is
named by its URL's origin (`AAdapter.origin`), since a path or query may carry
a credential. Except for a model provider's, a remote's error code or request
id is quoted only when it is an identifier (`AAdapter.identifier`).

A model provider's error is passed through to the caller exactly as the provider
sent it, on every status and whichever key was used, after the venue's words and
the status (`LangChainAdapter.providerNote`). It stays in the failure's message
through jobs and agents: a failed chat or task, a suspended agent's `error` and
what a request to that agent is told all carry it whole. Whoever may use a key
may see what the provider says about it, and a provider that puts a secret in an
error message has made its own mistake, so the venue neither edits nor shortens
the text.

The whole answer also stays as the cause of the exception the adapter raises:
langchain4j's `HttpException`, with the status and the response, is in its cause
chain, in process only, for an adapter that wants more than the message.

The job also records what the provider said as fields, its status and its own
code among them, with an `errorCode` that says whether the provider got the
request at all ([MODELS.md §5.3](MODELS.md#53-inference-options-and-upstream-support)).

A provider that declined to answer is the exception: its own explanation never
reaches the message. The failure is a `ModelDeclinedException`, which a job
records as `errorCode: "model:declined"` with the provider, model and category
in `info` ([MODELS.md §5.3](MODELS.md#53-inference-options-and-upstream-support)).

A database's error text may quote stored values, so the `sql` adapter never
passes it on. The caller gets what failed, the SQLState and vendor code, and,
from convex-db's Calcite parser and validator, the message for a statement it
cannot parse or validate: that is checked before any row is read and quotes
only the caller's own statement. The venue logs the database's full text.

A remote MCP tool that reports an error has answered the call, and its error
text is the tool's output. The `mcp` adapter fails the call with that text,
attributed to the tool by name; a failure to reach or call the server follows
the rules above.

## Types

| Type | Meaning |
|---|---|
Every type extends `CoviaException`. Each means what one of COG-21's statuses
means, so a route's status and the type agree, though the route still chooses
the status by the situation it describes.

| Type | Meaning | JDK counterpart |
|---|---|---|
| `InvalidInputException` | The caller's input is wrong; the message names the field or value and why | `IllegalArgumentException` |
| `InvalidDefinitionException` | A definition the request uses (an operation, orchestration, agent or skill) is malformed; not the caller's direct input | |
| `WrongScopeException` | A scope-bound namespace (`n/`, `c/`, `t/`) is used outside the scope it needs | |
| `UnsupportedException` | What was asked is never possible here: no such facility, an option or format it does not offer, or a facility switched off on this venue | `UnsupportedOperationException` |
| `InvalidStateException` | The request is valid, but the current state of what it addresses does not allow it, such as a message to a finished job; it will not succeed until that state changes. `ConflictException` refines it for a value that cannot stand beside one already there | `IllegalStateException` |
| `NotFoundException` | A named thing does not exist; carries the reference | `NoSuchElementException` |
| `AuthException` | The caller is not authenticated or not authorised. `CapabilityDeniedException` refines it for a capability the request's authority lacks, and carries the resource, the ability and the authority refused; `ForbiddenException` for a rule that forbids the request whatever the caller holds | `SecurityException` |
| `RateLimitException` | A venue a client called kept answering 429 after the client's retries; carries the venue's retry hint | |
| `UnavailableException` | Something the request depends on failed or could not be reached; retrying later may succeed. `RemoteFetchException`, `ShuttingDownException` and `StillStartingException` refine it | |
| `ResponseException` | A remote service answered with an error or a malformed response | |
| `ConfigurationException` | The setup a request runs under is wrong or incomplete: the operator's configuration, or the settings and credentials the caller supplied for a dependency (a refused key, a missing model). Every request made the same way fails until it is fixed | |
| `IntegrityException` | Data the venue keeps for itself failed its integrity check; the venue's own failure, logged once at ERROR | |
| `JobFailedException` | A job the caller awaited failed; carries the job | |
| `FaultException` | A fault in code the request ran, reported by the scope it happened in; names what failed and whose code it was. Not the caller's to fix | |

Invalid input and invalid state are different. A bad value in the request is
`InvalidInputException`. A request the target's current state does not allow,
such as a message to a finished job or a resume of a job that is not paused,
is `InvalidStateException`, or `UnavailableException` when the situation can
clear by itself. A request no state of the target would allow, such as a
pause of a job whose operation cannot pause, is `UnsupportedException`.

A refusal for want of authority is always an `AuthException`, whatever was
being attempted: reading data the caller may not see is an authority failure,
never another type. An authority check comes before any work that could fail
for another reason, so a caller without the right grant learns only that.

## Where a failure is typed

**At the level that knows what was being attempted.** Code that knows what its
caller asked for throws the Covia type: an operation checking its input, a
handler refusing a request.

**A utility may throw a JDK exception.** A utility or parser that does not know
who called it may throw `IllegalArgumentException` for an argument it cannot
take. The code that called it catches it and decides: handle it, or rethrow as
the Covia type for what it was attempting, with the cause chained.
`ToolCallArguments.parse` is one; `AbstractLLMAdapter.parseToolArguments`, which
knows the arguments came from a model, rethrows as `InvalidInputException`. One
that escapes instead is a fault of the scope it escapes.

**An adapter's settings are refused as its configuration.** An adapter's
`configure` refuses a setting with `ConfigurationException`, whoever supplied
it: the operator's venue config at start-up, enable or module load, or the
caller of `venue:adapter/configure`, who gets it unchanged. A malformed
setting and one that cannot work on this venue are the same failure. The
message gives the setting's path and the rule it breaks, never what was given
([ADAPTERS.md](ADAPTERS.md)). Work
that fails as valid settings are applied, such as a listener on a port in use,
is `UnavailableException`, since retrying later may succeed
([ADAPTERS.md](ADAPTERS.md)). Only a request whose `config` is not an object is
invalid input.

**An adapter that cannot start is unavailable.** Whether it refused its
settings or its start failed, it is treated as stopped while the venue runs
on: its own operations are refused with `UnavailableException` naming the
adapter, and what else depends on it treats it as a disabled adapter. Why
it failed goes to operators only, in the log and `venue:adapters`
([ADAPTERS.md](ADAPTERS.md#an-adapter-that-is-not-running)).

**A shared parser leaves the choice to each caller.** A parser that reads both
an adapter's settings and an operation's input, such as a messaging bot spec, a
Claude Code project or a P2P peer address, throws `IllegalArgumentException`.
`configure` rethrows it as `ConfigurationException` and the operation as
`InvalidInputException`.

**Library exceptions are wrapped where the call is made.** Convex parsing, JSON,
IO and HTTP client failures are caught by the caller and rethrown as the type
for what was being attempted, with the cause chained.

**Sealed data that does not open is an integrity failure.** The venue seals
secrets and connected accounts under its own key, and checks at mount that
the key matches the store, so a record that does not open, is not a sealed
record, or names a key version the venue cannot derive has been altered or
damaged, or the venue key is misconfigured. It is an `IntegrityException`.
The message names the record, never its content, and says who can replace it
and how: the owner by setting it again, or the operator by restoring the key
or removing the record. The failure that revealed it is chained as the cause;
like the message, it never quotes the record. It is logged once at ERROR, so
the operator learns of it. The secret store, which does not know whose
secrets it holds, only detects it; the code that reports it, knowing whose
data it is, raises it with `IntegrityException.found`, which logs it naming
the owner. One that escapes unlogged is logged by the scope it escapes, as a
fault is (`FaultException.within`).

**Internal invariants stay JDK exceptions.** "Called before prepare", "already
started" or an impossible state are bugs, and `IllegalStateException` reports
them as such: a fault of the scope it escapes.

**Checks return reasons.** A check returns `null` when it passes and a reason
when it does not (`CapabilityChecker.allows`, `VenueAuthenticator.Verdict`). Its
caller turns the reason into the type that fits.

**Catch narrowly.** A catch covers only the step whose failure it handles.
Catching a JDK type around a wide block turns a bug deep inside into an
expected answer.

**Awaiting.** `AAdapter.await` rethrows a failed future's runtime cause
unchanged. A timeout becomes `UnavailableException`, and an interrupt a
`CancellationException`. A checked cause stays wrapped, as the fault it is,
for the scope awaiting to report.

## Surfaces

An integrity failure is answered as a fault is, with its message in place of
a report.

| Surface | Expected failure | Fault | Contract |
|---|---|---|---|
| REST | The status the route lists for the situation, with the reason as the error body's `detail` (RFC 9457 problem details, written by `ApiErrors`); a refusal the route does not list is a 400. A failed `/run` adds its job's `errorCode` and `info`, when it has them | 500 with the report as `detail`; one the venue reports for the request names its id (`X-Request-Id`) | COG-21; [READ_API.md](READ_API.md) for `/values` |
| Jobs | `FAILED` with the reason as `error`, and an `errorCode` and `info` where the adapter or the failure's type defines them | `FAILED` with the report as `error` | COG-8; [JOBS.md](JOBS.md) |
| Agent tool loop | An `Error:` result carrying the reason | An `Error:` result carrying the report | [AGENT_LOOP.md](AGENT_LOOP.md) |
| MCP | A tool result marked `isError` carrying the reason | A tool result marked `isError` carrying the report | [OPERATIONS.md](OPERATIONS.md#mcp-exposure) |
| A2A | The JSON-RPC error the situation maps to; a task that did not complete says why in its status message | `INTERNAL` with the report | [A2A_AGENTS.md](A2A_AGENTS.md#errors) |
| Other HTTP routes (sign-in, OAuth, WebDAV, embedder routes) | The route's own answer; a refusal it does not answer itself is a 400 with the reason | 500 with the report, which names the request id; HTML for a browser, Javalin's JSON otherwise | [CONFIG.md](CONFIG.md) for request ids |

On every HTTP route, what a handler throws after its response has started closes
the connection, since its status is sent and an error written there would end up in
the body ([EMBEDDING.md](EMBEDDING.md#routes)).
