# DLFS, File, and Vault Storage Surfaces

Convex DLFS components hold the filesystem in the venue lattice. The Java NIO
provider exposes mounted drives to file operations and WebDAV. Covia adapters
authorise the operations used by agents.

## Layers

1. **DLFS provider** — mutable, path-addressed CRDT filesystem state in the
   venue lattice. Each user's drives are signed with that user's DLFS key.
2. **WebDAV** — streaming transport mounted at `/dlfs/` when enabled. It is
   appropriate for large byte uploads/downloads, not structured agent
   operations. The venue does not authenticate these requests: each acts as
   the venue's public identity, outside the adapters' checks, so whoever
   enables WebDAV controls access in front of `/dlfs/`.
3. **Adapters** — `file`, `dlfs`, and `vault`, all using the same
   backend-neutral `FileOperations` implementation for shared file behavior.

## Authority boundary

Venue code, installed adapters and embedders are trusted to operate on the
lattice. When acting on a request, the adapter must first establish what the
caller may do. Convex verifies who signed the drive registry. Only Covia
knows which caller, grants, restrictions and resource rules apply to an
operation. A valid owner signature says nothing about the caller's permission.

Keep the original request context for every permission check. Resolve each
endpoint to its canonical resource and check the required ability before
using the owner's drive. For a cross-user operation the owner's context
selects the storage and signing key. Resolve any caller-supplied content
reference under the original request context, even when the destination
belongs to someone else.

| Action | Authority required on the canonical resource |
|---|---|
| List drives | `crud/read` on the owner's `dlfs` namespace |
| List, tree, read, stat or open content | `crud/read` on the requested path |
| Write or append | `crud/write` on the file |
| Set or clear metadata | `crud/write` on the existing entry |
| Create a file or directory | `crud/write` on the entry and the nearest existing directory above it |
| Create a new drive | `crud/write` on the drive and the owner's `dlfs` namespace |
| Delete an entry | `crud/delete` on the entry |
| Delete a drive | `crud/delete` on the drive itself |
| Copy | Read the source and create the destination |
| Move | Read and delete the source and create the destination |

For example, a grant to write `<ownerDID>/dlfs/docs/report.md` lets its
holder replace an existing report. If the report disappears during upload,
the replace-only condition fails at commit. Creating it again requires
write access to the directory. The adapter passes that decision to
`FileOperations` and Convex enforces the file condition atomically.

A mounted drive, NIO path or snapshot carries no Covia grant checks. Keep
these handles inside trusted code and use them only for the authorised work.
The same applies to [embedded transactions](EMBEDDING.md#user-data).
[WebDAV](CONFIG.md#dlfs-webdav) has a separate access boundary.

## Drive storage and editing

The `:dlfs` region maps each DLFS account key to a signed map of drive names
to directory nodes or deletion markers. A registry signature must match the
owner key. The receiving region has no signer. After authorisation,
`DLFSRegion.drives(owner, signer)` scopes signing to that owner's live
registry. Independent lookups share the region's drive identity, verification
rule, clock and persister. No stored data needs conversion.

A `DLFSDrive` presents a complete unsigned record through `value()`.
Its owner and name come from the registry slot. Only `root()`, the directory,
occupies that slot. Resolve a path on the drive being edited. An entry from
a live drive stays live even inside a transaction. The application transaction
opens one private registry per owner with `draftDrives(owner, signer)` on
the transaction root. It signs each changed registry once when the callback
succeeds. [Embedding](EMBEDDING.md#user-data) covers the
transaction boundary.

The adapters share Java NIO operations for host paths, DLFS and archive
entries. NIO and direct DLFS component edits use the same working directory,
clock and blob persister. A transaction can therefore use both on its own
drive. WebDAV uses live NIO mounts.

Both `file` and `dlfs` capture one immutable DLFS entry per read. For `list`
and `tree`, Convex mounts that directory as a read-only NIO view for the
traversal. Names, attributes and descendants come from the same version,
even during concurrent edits. Only the requested entries are visited.
A `stat` reads attributes and metadata together. An inline `read` decodes
the captured file blob. [Content references](#content-references) stream it.

## Common file contract

Operations with the same name have the same inputs and response semantics:

| Operation | Purpose |
|-----------|---------|
| `list` | List direct children with `name`, `type`, `size`, and `modified` |
| `read` | Read using `auto`, `text`, `bytes`, or `json` mode |
| `write` | Create/overwrite from exactly one of `content`, `value`, `bytes`, or `contentRef` |
| `mkdir` | Create a directory; `parents=true` creates missing parents |
| `delete` | Delete a target; `recursive=true` removes a populated directory |
| `setMetadata` | Set or clear a DLFS entry's metadata (see Metadata) |

Adapters may expose useful extensions. `file` and `dlfs` currently also expose
`tree`, `append`, and `stat`; `file` additionally exposes `move`, `copy`, and
configured-root discovery. DLFS additionally exposes drive lifecycle operations.

In a DLFS drive, a file that `create` or `write` makes or replaces changes in
one update, once all its content has arrived. Readers see the old file or the
new one, and content that fails part-way, such as an upload cut off, leaves the
drive as it was. Content uploaded to a DLFS reference and files that `archive`
extracts or zips into a drive are written the same way. `append` adds its
content as it arrives. A file cannot replace a directory: such a write fails as
a conflict.

`read` returns:

- `text`: UTF-8 `content`, or an error if the bytes are not valid text.
- `bytes`: base64 `content` with `encoding: "base64"`.
- `json`: parsed `value`.
- `auto`: UTF-8 `content` for text. A binary file in the caller's own drive
  answers `encoding: "binary"` and `ref`, its
  [content reference](#content-references) `dlfs/<drive>/<path>`, instead of
  the bytes. Any other binary file, on a host root or in another user's drive,
  answers inline base64 as `bytes` does. A `url` comes with the `ref` only
  where WebDAV serves the same file: WebDAV is enabled and the caller is the
  venue's public identity.

## Metadata

Every DLFS entry, file or directory, can carry one application-defined value,
which Covia stores without interpreting. `setMetadata` sets it, replacing any
it had, or clears it with null. It needs `crud/write` on the entry, which must
exist, and creates nothing: unlike other writes, it does not create a
component's own drive or root. It is offered by `dlfs`, by `file` for a DLFS
target, and by `vault`.
`stat` returns it as `metadata`, absent when there is none. The value belongs
to the entry:

- a move or rename takes it along;
- replacing a file's content in place, through an operation or WebDAV, keeps
  it;
- deleting the entry removes it, so an entry that later takes its path,
  created there or moved there, has only its own.

Both adapters give the authorised path directly to the provider, including
when its name contains literal URL escapes. The provider updates metadata
atomically on the current entry, preserving its content and modification
time. Host and temp files under `file` roots have no metadata, and
`file:setMetadata` refuses them.

## DLFS addressing and authority

DLFS uses the canonical DID-scoped resource namespace:

```text
dlfs/<drive>/<path>                    # caller's own drive
<ownerDID>/dlfs/<drive>/<path>         # another user's drive
```

The own-drive shorthand is canonicalised in the request's user namespace.
An unrestricted scope alone gives no access to another hosted user's private
drives. A presented grant can add access to the named resource. Access tokens
and callables can narrow that access, and the owner's applicable rules must
pass. The venue's public identity follows its configured public scope.
See [Covia authority](UCAN.md) and [resource rules](RULES.md).

Paths are normalised and jailed at the drive root before filesystem access.
Drive names are one non-empty segment and cannot contain `/`, `\`, or `:`.

A drive the caller names must exist: only `createDrive` creates one (over
WebDAV, `MKCOL /dlfs/<drive>/`). Every other operation, writes included, fails
with no such drive on a drive that is absent or deleted, and leaves the owner's
drives and keys as they were; over WebDAV it answers 404. This holds for `dlfs`
operations, content references to `dlfs/<drive>/<path>`, and a caller's
`destination`.

Creating an entry changes the directory that holds it. A write that creates a
file or directory therefore needs `crud/write` on that directory, or on the
nearest one that exists when several levels are missing, as well as on the
entry. A grant over an existing file changes it but creates nothing. Likewise,
creating a drive adds it to its owner's drives, so `createDrive` needs
`crud/write` over `[<owner>/]dlfs`; a grant over the drive alone does not
create it. An owner with no account yet is admitted as on their own first
request ([`users.autoCreate`](CONFIG.md)).

Operations name the drive in `drive`: a bare name, or `<ownerDID>/<drive>` for
another user's drive under their grant. `createDrive` and `deleteDrive` also
accept `name` as an alias for a bare name.

`renameDrive {drive, to}` gives a drive a new bare name in one update of its
owner's drives, and answers `{renamed, name}`. The files keep their content,
metadata and modification times, and nothing is copied. Like `file:move`, it needs `crud/read`
and `crud/delete` on the drive, and what `createDrive` needs for the new name:
`crud/write` over `[<owner>/]dlfs`. It changes nothing and fails when:

- the drive is absent or deleted: no such drive;
- a live drive already has the new name, the drive's own name included: a
  conflict. The name of a deleted drive can be used;
- the venue's configuration names the drive, for Vault or a DLFS-backed `file`
  root, which find it by name: a conflict.

References and grants name a drive, so those to the old name do not follow it.
The old name is free for a new drive.

A component that names its own drive creates it, as the drive's owner, with
its first write there. These drives are Vault's configured drive, a DLFS-backed
`file` root (with its subpath), and the drive a messaging provider or speech
stores media in by default (`<owner>/dlfs/<provider>/`). Like a user's
namespaces, such a root counts as present. The write is authorised as usual:
a new file at the drive's root needs `crud/write` over the drive. Only then is
the root created. Messaging and speech go through `DLFSAdapter.ensureDrive`.
Reads never create a drive.

## File adapter

The File adapter supports operator-configured host, temporary, and DLFS-backed
roots. Host/temp targets use `file://<root>/<path>` capabilities.

A host or temporary root confines every write to what is really inside it. A
path is followed through any links and refused if it leads outside the root,
and a write never follows a link at the file's own path: writing to a link is
refused as bad input. Every route that writes into a root applies both checks,
`archive:extract` included, for each file it writes.

DLFS-backed configured roots are aliases and optional subtree jails, not a
second authority namespace. Their capabilities always name the underlying
canonical DLFS resource. A `file://alias/...` grant cannot authorize DLFS data.

File operations also accept canonical DLFS paths directly without a configured
root. Omit `root` and pass the canonical path in `path`; `move` and `copy`
accept the same forms in `from` and `to`. Each endpoint is authorised under
its own root. The adapter uses `localPath` to check containment across NIO
handles, then passes the original paths to the provider. Moves between aliases
of one working drive are atomic. Different owners' drives stay distinct even
when their names match. Copying a directory that holds anything is refused, since a copy
takes no contents. A read-only alias can
supply a copy source. A move requires writable roots at both ends. The
alias's read-only flag applies to access through that alias. Use a resource
rule to restrict the underlying path across adapters.

## Vault adapter

Vault is a convenience binding over DLFS. It removes the `drive` input and
injects the operator-configured `adapters.vault.drive`, which defaults to
`vault`. Runtime behavior delegates through DLFS's typed operation boundary;
there is no separate vault filesystem implementation or permission model.

Vault creates its configured drive with its first write; until then a read
finds no drive. Enabling Vault without a
declared encrypted Etch policy emits an operator warning because DLFS content
may otherwise be stored unencrypted at rest.

## Content references

`DLFSAdapter` is also a `ContentProvider`, so canonical DLFS file references can
be used with `GET /api/v1/content/<ref>`, `asset:content {ref}` and every
operation with a `contentRef` input. Each lookup captures the file's immutable
blob. Its size and any later streams refer to that version even if the path
changes. Resolving the same reference again sees the new file. Streams
traverse blob chunks on demand.

Whole-file writers persist completed chunks through the host as the upload
arrives. Convex checks the authorised create or replace condition in the
update that installs the file. A create-only upload conflicts if another
writer created the file first. A replace-only upload reports a missing file
if it was deleted. Both outcomes describe the entry at that check, even if
the path changes again.

A cross-user write resolves a caller-supplied `contentRef` under the caller's
authority, never the drive owner's authority. The historical `asset` input
name remains an alias for compatibility.

DLFS is not a replacement for immutable content-addressed assets and should not
contain format-specific parsing logic. Those concerns belong to asset storage
and dedicated adapters respectively.
