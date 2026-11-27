# Tailscale adapter

The `tailscale` adapter reads the Tailscale daemon (`tailscaled`) running on
the venue's host: the daemon's state, the devices on the tailnet, and which
device and user are behind a tailnet address. Its one setting is in
[CONFIG.md, Tailscale](../CONFIG.md#tailscale-adapterstailscale).

## The host is the tailnet node

The venue does not join a tailnet itself. The operator installs Tailscale on
the venue's host and logs it in (`tailscale up`); the host then has a tailnet
network interface, so the venue's ordinary sockets reach tailnet devices and
tailnet devices reach the venue's listening port. The adapter adds what the
daemon knows: who a device is, and whether it is online.

The adapter assumes the daemon is running and asks it afresh on each call, so
the daemon may start, stop or log in after the venue does. It never starts the
daemon, logs it in or changes its settings. When the daemon cannot be reached,
an operation fails as unavailable and names the socket it tried; the adapter
itself stays running.

## Operations

All three are venue-owned and read-only: each requires `tailscale/read` on
`<venue DID>/tailscale`.

| Operation | Input | Answer |
|---|---|---|
| `tailscale:status` | none | The daemon's state and this machine's place on the tailnet |
| `tailscale:peers` | none | `{peers}`: the other devices, ordered by name |
| `tailscale:whois` | `{address}`: a tailnet IP, optionally with a port | The device behind the address |

### Device

`peers` lists devices, `status` gives this machine as `self`, and `whois`
answers one, all in this shape. Fields the daemon does not report are absent.

| Field | Meaning |
|---|---|
| `id` | The device's stable ID, which survives renaming |
| `name` | The first label of its MagicDNS name, such as `muse` |
| `dnsName` | Its full MagicDNS name without the trailing dot, such as `muse.tail1234.ts.net`; usable as a host name on the tailnet |
| `addresses` | Its tailnet IPv4 and IPv6 addresses |
| `os` | Its operating system as Tailscale reports it |
| `online` | Whether it is connected to the tailnet; from `whois` only when the daemon knows |
| `tags` | A tagged device's tags, such as `tag:server`; a tagged device has no `user` |
| `user` | `{login, displayName}` of the user who owns an untagged device |

### Status

| Field | Meaning |
|---|---|
| `state` | The daemon's own state: `Running` when connected; `NeedsLogin`, `NeedsMachineAuth`, `Stopped`, `Starting`, `InUseOtherUser` or `NoState` otherwise |
| `version` | The daemon's version |
| `authURL` | Present while a login waits for someone to open this link |
| `self` | This machine as a device |
| `tailnet` | `{name, magicDNSSuffix}` of the tailnet the machine is on |
| `health` | Warnings the daemon reports, if any |

### Failures

| Failure | Type |
|---|---|
| The socket cannot be opened: the daemon is not running, or the venue's OS user may not connect | `UnavailableException`, naming the socket |
| The daemon does not answer within ten seconds, refuses the request, or answers something unreadable | `UnavailableException` |
| `whois`: no device has the address | `NotFoundException` |
| `whois`: no address, or one the daemon rejects | `InvalidInputException` |

## Reaching the daemon

The adapter speaks to the daemon's LocalAPI: HTTP/1.1 over its local socket,
with the Host header `local-tailscaled.sock`. The JDK's HTTP client speaks
over neither transport, so `LocalApi` opens a connection for each request,
sends it with `Connection: close` and reads the answer to its end.

On Windows, tailscaled identifies a client by impersonating it as the
connection is accepted, before reading anything, which Windows allows only
when the client opened the pipe at the identification impersonation level.
The JDK's file APIs cannot ask for that, so `WindowsPipe` opens the pipe
through kernel32 with the Foreign Function and Memory API, as Tailscale's own
client does. That class is built only on Java 25 or later, and the venue
loads it reflectively: on older Java, or a build made on one, the adapter's
operations on Windows fail as unavailable and say why. Run the venue with
`--enable-native-access=ALL-UNNAMED` to keep the JVM from warning about the
native call.

| Platform | Default socket |
|---|---|
| Linux and other Unix | `/var/run/tailscale/tailscaled.sock` |
| macOS, open-source `tailscaled` | `/var/run/tailscaled.socket` |
| Windows | the named pipe `\\.\pipe\ProtectedPrefix\Administrators\Tailscale\tailscaled` |

The Mac apps from the App Store and Tailscale's website serve the LocalAPI on
a local TCP port with a token instead, which the adapter does not support.

The daemon decides what the venue's OS user may do. On a Unix socket every
local user may read, which is all these operations do. On Windows any user
allowed to connect may read, but the daemon serves one Windows user at a time
(plus SYSTEM), so a venue running as a different user from the one signed in
to Tailscale may be refused.

Tailscale's Go client marks its status and whois calls as stable; the rest of
the LocalAPI carries no such promise. The adapter reshapes the daemon's JSON
into the forms above, so a change in Tailscale's format stays inside it.
