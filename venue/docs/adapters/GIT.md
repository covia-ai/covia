# Git adapter

The optional `git` adapter (module `covia-git`) gives users and agents Git
repositories: versioned files with branches, commits, merges and history.
Settings are in [CONFIG.md](../CONFIG.md#git-repositories-covia-git). This
document is the contract callers rely on, and the design behind it.

Everything here is local: no operation contacts another host, or runs the
`git` program.

## Repositories

`repo` names one of two kinds.

| | Lattice repository | Ordinary repository |
|---|---|---|
| Named | `<repo>`, or `<user>/git/<repo>` for another user's | `file://<root>/<folder>` |
| Kept | In the venue, for its owner, as a DLFS drive is | On the venue's disk, in a [file root](../CONFIG.md) with `readOnly: true` |
| Operations | All | Those that read |
| Made by | `git:createRepository` | The operator, outside Covia |

A repository's name has up to 100 letters, digits, `.`, `_` and `-`, and starts
with a letter or digit. A new repository has one branch, `main` unless `branch`
names another, holding an empty first commit, so a branch always has a commit
to start from. Lattice repositories are deleted with their owner's account.

An ordinary repository is bare, or a folder with its own `.git` folder. One
that uses files outside that folder is refused: a `.git` that is a link or a
file (a worktree or a submodule's checkout), objects borrowed from another
repository, links among Git's own files, or a configuration that includes
another file. A full clone can be read. Git settings of the machine and of the
account the venue runs under have no effect.

## Rights

The rights are those of files and drives, and there are no others.

A lattice repository is `<owner>/git/<repo>`, its branch
`<owner>/git/<repo>/heads/<branch>` and its tag `<owner>/git/<repo>/tags/<tag>`.
Its owner may do everything. An agent or token limited to certain resources,
and another user, need a grant over the resource, which may be the whole
repository, one branch, or a group such as `git/<repo>/heads/agent`, covering
`agent/one` and `agent/two`.

| Operation | Needs |
|---|---|
| `listRepositories` | `crud/read` on the caller's own `git` |
| `createRepository` | `crud/write` on the repository and on `git` |
| `deleteRepository` | `crud/delete` on the repository |
| `branches` | `crud/read` on the repository |
| `log`, `show`, `list`, `read`, `diff` | `crud/read` on each version named |
| `commit` | `crud/write` on the branch |
| `merge` | `crud/read` on both versions, `crud/write` on `into` |
| `createBranch`, `createTag` | `crud/read` on the version it starts from; `crud/write` on the new name and the level that holds it |
| `deleteBranch` | `crud/delete` on the branch |

A commit id, or no version at all, takes the whole repository, since a commit
may be in any branch. The history of a branch is part of the branch. Creating
a branch adds an entry to the level above it, as creating a file changes its
folder: `agent/one` needs `crud/write` on `git/<repo>/heads/agent` too.

A `contentRef` in a commit or a merge is read with the caller's own rights,
whoever owns the repository.

An ordinary repository is read under `crud/read` on `file://<root>/<folder>`,
as `file:read` reads it. A file root is shared: every signed-in user may read
every repository in it, `.git` included.

## Versions

`at`, `from` and `to` name a version: a branch, `tags/<tag>`, or a commit's full
40-character id. Without one, reads use the default branch. Short ids and
expressions such as `main~2` are not accepted, so that what a caller names is
what its grant is checked for.

A branch or tag name is one Git accepts, that does not start with `heads/`,
`tags/`, `remotes/`, `refs/` or `-`, is not `HEAD` or a commit id, and has no
`%` or `#`. Ordinary repositories may hold other names; those are listed, and
can be read by commit id.

## Changing a branch

`commit`, `merge` and `deleteBranch` take `expected`, the full id of the commit
the caller last saw the branch at. If the branch is at another, the operation is
refused and nothing changes, so no one's work is replaced unseen. The caller
reads the branch again and redoes its change. `createBranch` and `createTag`
refuse a name in use, and one that would be inside another or hold it (`a` and
`a/b`), which Git cannot store. A tag cannot be moved or deleted.

A change is one transaction: the branch moves together with every object it
needs, or nothing is stored.

**`commit`** takes whole files. Each entry of `changes` has a `path` and either
`delete: true` or its content, as `file:write` takes it (`content`, `value`,
`bytes` or `contentRef`). Deletions are made first, so a commit can put a file
where a folder was. A file keeps its executable bit. Refused: a path named
twice, a file where a folder is or under another file, writing over a link or
submodule, a name that Git reserves or that Windows or macOS cannot hold, and a
commit that would change nothing.

**`merge`** answers one of:

- `merged: true` with `commit` equal to `expected`: `into` already had it all.
- `merged: true` with the commit of `from`: `into` only had to catch up.
- `merged: true` with a new commit whose parents are the two versions.
- `merged: false` with `conflicts`, the files both sides changed in ways that do
  not combine. Nothing changed. The caller repeats the merge with a
  `resolutions` entry, in the form of a commit's `changes`, for every one.

**`deleteBranch`** also removes the commits and files that no other branch or
tag leads to. The default branch cannot be deleted.

**Authors.** A commit's author and committer are the same: `author` as given,
else the repository's own, given when it was created, else the name `Covia` with
no email address. Commits never carry the caller's DID, because history is
copied wherever the repository goes; who ran an operation is in its job record.

## Reading

- `log` answers up to `limit` commits (50 when absent, at most 500), newest
  first. `next`, when present, is the `after` for the older ones.
- `show` and `diff` list files as `added`, `modified` or `deleted`. A renamed
  file is one of each. `diff` adds the changed lines as a unified diff.
- `read` answers as `dlfs:read` does, with the `commit` it read from. In mode
  `auto` a binary file gives only its size and type. A symbolic link is never
  followed: its `target` is returned. A submodule cannot be read.
- `truncated: true` marks an answer cut to the venue's limits.

Limits on size, depth, count and time are settings. A request beyond one is
refused with the limit in the message.

## Design

- **One storage model for the default.** A lattice repository keeps each Git
  object as a value under its Git id, in the adapter's own state, so it is
  stored, backed up and deleted with the rest of the venue's data. DLFS is not
  used to hold a `.git` folder: Git's file format depends on file system
  behaviour DLFS does not have, and one value per object merges and is
  collected without repacking.
- **JGit's public API only.** The repository is a JGit `Repository` over one
  version of that state. Objects an operation makes stay in memory until the
  transaction that moves the branch.
- **Ordinary repositories are read, never written.** Someone else is working in
  them, with their own tools, locks and hooks.
- **Remotes can follow.** `repo` already says where a repository is, versions
  leave room for `remotes/…`, and `expected` is what a push needs. Objects from
  elsewhere would need the checks on paths and sizes that `commit` makes here.

## Not here

Remote hosts (clone, fetch, push), copying between a repository and a drive,
rebasing, cherry-picking, stashes, submodule contents, hooks, signed commits,
Git LFS and `.gitattributes` rules.
