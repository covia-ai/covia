# WebSocket adapter

The `websocket` adapter keeps WebSockets open to other servers for a user or an
agent. `adapters.websocket` in [CONFIG.md](../CONFIG.md) is its configuration.
WebSocket routes the venue serves are in
[EMBEDDING.md](../EMBEDDING.md#websocket-routes).

## Operations

| Operation | Does | Needs |
|---|---|---|
| `websocket:connect` | Opens a socket under a name and keeps it open | `websocket/manage` on the socket, `outbound/websocket` for the address |
| `websocket:send` | Sends a text message, or a JSON value as text | `websocket/send` on the socket, the sender's own `outbound/websocket` |
| `websocket:receive` | Reads messages received, waiting for one if asked | `crud/read` on the socket |
| `websocket:list` | Lists sockets and their state | `crud/read` on each |
| `websocket:close` | Closes a socket and forgets it | `websocket/manage` on the socket |

A socket's resource is `<owner>/x/websocket/<name>`. An agent's sockets are in
its owner's namespace, so its owner can see and close them. `x/websocket` is a
read-only view of what `list` shows, by name. Other authority is in
[OUTBOUND.md](../OUTBOUND.md).

## A socket's life

A socket stays until it is closed, or its user, or the agent that opened it, is
deleted. Whenever its connection ends, the venue connects again after a random
wait that grows from one second to a minute while connections fail, and it opens
every socket again when it starts. A socket that cannot connect is kept and keeps
trying: its `state` is `retrying` and its `error` says why.

It acts as whoever opened it, as scheduled work does
([GRID_SCHEDULER.md](../GRID_SCHEDULER.md)): the venue keeps who that was, the
grants they presented, and the token or callable that narrowed them, and works out
what that allows at each connection and each message. Narrowing an agent's caps
therefore stops its sockets connecting again, but does not close an open one.

Credentials are kept as references, `s/NAME` or `oauth/<provider>`, and read
afresh at each connection. A header that carries a credential is refused as plain
text. The address is kept as given, and shown without its query.

Only text messages are supported. A connection that sends a binary message, or a
text message over 1 MiB, is dropped and opened again.

## Messages

Each message goes to one place, and is kept to be read as well:

- **The session that opened the socket**, when an agent opened it in one and did
  not set `notify` to false. It is added as a message from `x/websocket/<name>`,
  never as one from the agent's owner, and wakes the agent. A session with 50
  messages waiting takes no more until its agent has read some, and a message
  over 16,000 characters is cut short; `receive` has every message whole.
- **An operation**, when one is given: it runs as whoever opened the socket, with
  the fixed `input` and the `message` and `socket` added. The next message is read
  when it has finished, so messages are handled in order and one at a time, and a
  fast sender waits. An operation that never finishes holds its socket.
- **Nowhere else**, otherwise.

A message that could not be delivered leaves the socket open, with the reason in
its `error`.

The latest 200 messages, up to about two million characters, are kept in memory
for `receive`, and are lost when the venue stops. Their ids rise across a restart,
so a reader's `after` still holds, and `missed` says when messages since it are no
longer kept.

What arrives was written by whoever is at the other end: it is data to the agent
that reads it, never an instruction.
