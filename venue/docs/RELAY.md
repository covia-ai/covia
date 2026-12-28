# Relay

A relay lets a venue that nothing can connect to, such as one on a person's own
computer, answer requests from outside. The private venue opens a link to a
public server, requests go down the link and answers come back up it.
`covia.venue.relay` has both sides for an application to use:

- **`RelayServer`**, the public side, keeps the links and passes requests down
  them. It runs on any Javalin server whose links sign in as a venue's routes do.
- **`RelayClient`**, the private side, keeps one link open and answers what comes
  down it from the functions it was given. Nothing else can be asked through it.

It relays and does not queue: a request is carried once, to a venue that is
there, or its caller is told otherwise. Chat messages kept until a device
collects them are another mechanism, a messaging binding's `relay` handler
([ADAPTERS.md](ADAPTERS.md#relays-one-provider-binding-many-principals)).

## Who does what

| Covia's relay | The application |
|---|---|
| The link: opening, keeping, replacing and closing it | Where links are opened, and the credential they sign in with |
| Passing each request once and saying how it ended | The route a caller uses, and what each ending looks like on it |
| Limits on size, time, calls in progress and memory held | Who the caller is and which venue it may reach; limits on rate |
| Asking whether a venue may have a link, and when | The answer |

A relay reads no request and no answer, and neither logs nor stores what they
carry. The public side does hold each one in memory while it passes, so whoever
runs it could read it: a relay does not encrypt from end to end.

## The public side

```java
var relay = new RelayServer(RelaySettings.DEFAULT, venue -> members.refusal(venue)); // null to allow
routes.add(r -> relay.register(r, "/app/link", AUTHENTICATED_IDENTITY, RATE_LIMITED));

relay.call(venue, new RelayRequest("mcp", "POST", headers, body))
    .whenComplete((answer, failure) -> …);
```

A venue is known by the identity its link signed in with
(`AuthMiddleware.getAuthenticatedIdentity`). The admission function is asked when
a link opens, at every poll, before every call, and every `checkMillis` while a
WebSocket is open; a venue it refuses loses its link at once. `drop(venue)` does
so without waiting to be asked.

`RATE_LIMITED` counts each opening, each poll and each answer posted against the
venue: allow two posts for a call carried by poll. The venue's default limits do,
many times over. An answer that a limit refuses is not posted again, and its call
times out.

The links are in this process's memory. With several public servers, a call must
reach the one its venue is linked to.

### How a call ends

A call always ends, with its answer or with a failure:

| Failure | Means | May have run |
|---|---|---|
| `RelayException`, `NOT_REACHED` | The venue never had the whole request: it is not connected, did not come back in time, or the relay is carrying all it can | No |
| `RelayException`, `LOST` | The venue had the request, and the link ended before its whole answer arrived, or the answer was too large | Yes |
| `RelayException`, `TIMED_OUT` | The venue had the request and did not answer within `callMillis` | Yes |
| `InvalidInputException` | The request is larger than `maxRequest` | No |
| `RateLimitException` | The venue has `maxCalls` in progress | No |

A request is handed over when its last piece starts down a WebSocket, or when it
is put in the answer to a poll. It is never sent again after that, even when the
relay cannot tell whether it arrived: whether to repeat it is the caller's to
decide. A request cut short is never run, and an answer cut short is never
passed on.

A venue that goes without saying so is expected back for `reconnectMillis`, and
calls made meanwhile wait for it. One that closes its link is gone at once.

## The private side

```java
var link = new RelayClient(
    () -> new SocketTarget(URI.create("wss://relay.example/app/link"), Map.of("Authorization", bearer())),
    RelaySettings.DEFAULT,
    Map.of("mcp", venue.relayedMcp(RelaySettings.DEFAULT)));
link.start();
```

The target is asked for before each opening and each post, so a credential can be
made fresh each time. A request's kind picks the function that answers it, on a
virtual thread of its own; a kind without one is answered 501. `state()` says how
the link is and `polling()` how it is carried.

It opens a WebSocket. After three failures in a row it polls instead. It tries a
WebSocket again every `againMillis` or less, and also as soon as polls work after
failing, since then it was the public side that was away, as when it restarts. A
WebSocket that opens and carries nothing for ten seconds counts as a failure, as
behind a proxy that does not pass them. A refusal such as 401 or 403 does not,
since a poll would be refused too: it tries again after a growing wait.

A venue has one link, its newest. When two processes link as the same venue, the
later one takes it and the earlier waits about `againMillis` before it tries
again. A process that changes from polls to a WebSocket can still answer the
calls its polls took.

A WebSocket older than `maxAgeMillis` is closed when no call is in progress, or
an hour later whatever is, and opened again with a fresh credential. Calls made
meanwhile wait, as for any reconnection.

## MCP through a relay

`VenueServer.relayedMcp(settings)` answers relayed MCP requests from the venue's
own `/mcp`, so a remote caller meets the server, tools and sign-in that a local
one does, whether the venue's own or an application's
([EMBEDDING.md](EMBEDDING.md#mcp)). Except that:

- **it always signs in.** A venue's public access is for those who can reach it,
  and through a relay anyone might;
- **it counts apart from this machine.** Refused credentials spend the budget of
  relayed requests, which all of them share, never that of programs here.
  `RelayedRequests.isRelayed(ctx)`
  tells an application's own filter that a request is not from this machine,
  whatever its address says. Nothing outside the process can make that mark;
- **its route says `transport: "relay"`** ([AUTHORITY.md](AUTHORITY.md));
- **its answers are whole.** There is no stream to listen to, and a tool still
  running after three quarters of `callMillis` answers with the job to collect.

Only the headers MCP and sign-in use are passed on. An application whose callers
present something else exchanges it first, in a function of its own that then
calls this one.

## On the wire

Version 1. Both carriers use one path, and sign in with the request that opens or
posts. Each also has the header `Covia-Relay-Process`, 8 to 64 letters, digits or
hyphens that name the process, so one that restarted is told from one that came
back. Messages are JSON objects, and bodies are text.

**A request** is `{id, kind, method, headers, body}` and **an answer** `{id,
status, headers, body}`.

**Over a WebSocket** the public side sends `{ready: true, version: 1}` when it
opens, the private side answers with the same, and the link is then in use. A
request or an answer goes in pieces: the first has every field, the rest `id` and
`body`, and all but the last `more: true`. `{id, cancelled: true}` ends a request
whose rest will not come. The public side closes with 4000 when it stops, 4001
for a fresh link, 4002 when a newer link took the venue's place, 4003 when the
venue may not have one, and 4004 when the private side has not answered within ten
seconds. The private side closes with 1000 when it leaves.

**By poll** the private side posts `{version: 1, wait}` and is answered `{calls:
[…]}`, whole requests, as soon as there are any and within `wait` milliseconds or
the relay's `pollMillis`. Its first poll adds `fresh: true`, which takes the
venue's link, and asks for no wait; `leaving: true` gives it up for good, so a poll
of that process that arrives after it is answered with no calls and takes no link.
It posts each answer by itself, as `{version: 1, answer: {…}}`.

| Status | To a post |
|---|---|
| 200 | A poll's calls |
| 204 | The answer was taken |
| 400 | The message or the process header is out of form |
| 401, 403 | It did not sign in, or may not have a link |
| 404 | No call of this venue, handed to this process, waits for that answer |
| 409 | Another process has the venue's link |
| 413 | The post is larger than `maxPost` |
| 503 | The relay is stopping |
