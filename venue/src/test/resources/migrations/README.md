# Release-written venue fixtures

Each archive here contains a complete, cleanly closed Etch store and its
`manifest.json`. Each was written by a **published release jar**, not by
current code with old-looking records inserted afterwards.

## Finished work

One per release line, reopened by its release before it was archived.

- `covia-0.9.11.zip`, from <https://github.com/covia-ai/covia/releases/tag/0.9.11>
  - Published jar SHA-256: `c5975145ff860c2d6d893ecfa832cdb9a7e532d71929f06a4d9b335d47269530`
  - Original store SHA-256: `834373255d9a54d2c66e2706219d940997e87578848b0cd7bdd9d1589fd564b6`
- `covia-0.10.0.zip`, from <https://github.com/covia-ai/covia/releases/tag/0.10.0>
  - Published jar SHA-256: `f0f4a4f369ac22482e414d1c0e5d64bd345e58eaeaa064c0f0b86118321eefc1`
  - Original store SHA-256: `e9d9c6fe5e427af1f43c3dea85c30f7973fba83234cbfb8af22a5b4628a7dee4`
- `covia-0.11.0.zip`, from <https://github.com/covia-ai/covia/releases/tag/0.11.0>
  - Published jar SHA-256: `d3ed087ab99391f1698fe6f6fba2dbe363548de4d3b2ad5a01edba8de027937d`
  - Original store SHA-256: `0671fbe759f62466cf4b3128c89f64f22a351789084eea04079bf0a505be6652`
- `covia-0.12.0.zip`, from <https://github.com/covia-ai/covia/releases/tag/0.12.0>
  - Published jar SHA-256: `f89084332043d2d198b86e11fbcf241ed3449ec2eedd745d768c993f2ad2eea3`
  - Original store SHA-256: `d0409ae39c7d23c110690302405016763ca9a568a4d906fa33c55944880d0284`
- Generator: `venue/src/test/java/covia/venue/VenueStoreFixture.java`
- Tests: `VenueUpgradeIT` opens every archive in process, and
  `VenueStoreMigrationIT` adds HTTP use and restarts. Fixtures are big, so
  all tests that open them are failsafe integration tests: `mvn verify` runs
  them, and so does CI.

The identities, seeds and secrets are public test data. Never use these venues
for real accounts. The generator and launch config bind to loopback and disable
anonymous access.

The corpus has Alice and Bob, each with a workspace containing nested values,
Unicode, a stored null and empty containers; a callable user operation;
encrypted secrets; a drive with text and binary files; a content-addressed
asset; a completed job, which 0.9.11 wrote with the old `prev` chain; and a
mock-LLM agent with a completed, titled session. Both users deliberately have
the same agent name. Alice also has a synthetic test-adapter scratch value,
with no bot started: 0.9.11's is at the old `w/adapters/test` route, written by
the venue user, exercising adapter-state migration; 0.10.0's is in the test
adapter's own state, at version 1, and 0.11.0's and 0.12.0's at version 3. The
first two then run the test adapter's later steps; the last two are already at
the current version.

## Unfinished work

The archives in `unfinished/` hold a venue closed in the middle of its work: a
running, a paused and a waiting job, a scheduled event, and an agent with
requests it has not answered, one of which names an `outputPath`. They are not
reopened by their release, which would carry the work on. `VenueUnfinishedWorkIT`
opens them, and checks how each piece of work goes on after the upgrade.

- `unfinished/covia-0.9.7.zip`, from <https://github.com/covia-ai/covia/releases/tag/0.9.7>: encrypted, with agent requests naming an empty session id
  - Published jar SHA-256: `445a82c8a3deed307718a34a2618573de6f1c917cf29665be8fd33f4a567fadb`
  - Original store SHA-256: `658830b025438dab7e9c493fc3a4ab92f28fb09aaf9ae136efb5621eccb3e0af`
- `unfinished/covia-0.11.0.zip`, from <https://github.com/covia-ai/covia/releases/tag/0.11.0>: with agent requests naming an empty session id
  - Published jar SHA-256: `d3ed087ab99391f1698fe6f6fba2dbe363548de4d3b2ad5a01edba8de027937d`
  - Original store SHA-256: `49060729b59c581264d9d04ed7f00d95790e7c304d8d82f1744e513609ab7a87`
- `unfinished/covia-0.12.1.zip`, from <https://github.com/covia-ai/covia/releases/tag/0.12.1>: encrypted, with a `remoteagent:request` following a request of the agent's
  - Published jar SHA-256: `d12a05e2548e0fb9476fb628711bf804cb613d00fb60efa604347b8a315d1576`
  - Original store SHA-256: `e5f1245cf751a329990d0884544348127ee2a2a8877532005105295196b408df`

An encrypted store has the index encrypted too, under a public test key,
`VenueStoreFixture.STORE_KEY`.

## Run

From the repository root:

```sh
mvn verify -pl venue -am '-Dit.test=VenueStoreMigrationIT' '-Dtest=none' '-Dsurefire.failIfNoSpecifiedTests=false'
```

For each archive, the test extracts a fresh copy, verifies its checksum, upgrades it, exercises
authenticated HTTP APIs, and reopens it twice. No download or older runtime is
needed to run the test. It also checks current-only job reads, account isolation,
secret decryption/rewrite, conversation continuation, extension CRUD, and user
export/import/clone/delete. Provider services are replaced by the built-in test
LLM. Existing crash tests cover abrupt termination separately; this test covers
release-to-release migration and graceful restart.

To retain a run, add `-Dcovia.migration.output=/absolute/path/to/directory`.
Each fixture's run goes in a new sub-directory named for its release, and the
harness refuses to overwrite a previous run. It retains the upgraded `venue.etch`, original
manifest, a `result.json` report, and `venue.json` for a loopback venue on port
18080. The manifest's store hash describes the original baseline; `result.json`
records the upgraded store's hash. After building the current jar:

```sh
java -jar venue/target/covia.jar /absolute/path/to/run/venue.json
```

Stop the running venue before opening its store with another process. The public
test identities use 32-byte seeds repeating `11` (Alice), `22` (Bob), `33`
(imported user), and `42` (venue operator), in hexadecimal. The cloned user (`44`)
is deliberately deleted by the rehearsal. Use ordinary audience-bound
`VenueAuth.keyPair` credentials for API calls.

For checking a **copy** of a retained run against another packaged build:

```sh
java -cp /path/to/candidate/covia.jar venue/src/test/java/covia/venue/VenueStoreFixture.java verify-updated /absolute/path/to/copied-run
```

`verify` checks an unmodified baseline copy; `verify-updated` checks the values
after the rehearsal. Opening a store can migrate it, so never aim a candidate
build at the original archive or a live/user-owned store. The full JUnit test is
the mutation/authority/transfer check; the standalone command checks fixture
readability through HTTP on the selected jar.

## Provenance and regeneration

Keep old fixture archives unchanged. Do not make a failing migration pass by
regenerating the baseline with a newer build. Each release line (0.9, 0.10, …)
gets one fixture of finished work, and one of unfinished work when what a
release leaves unfinished, or an embedder's stores, differ from those here;
every other migration step is tested on states built in tests
([MIGRATE.md](../../../../docs/MIGRATE.md#testing)).

To make a new release line's fixture, or to audit an existing fixture's
generator, download `covia.jar` and `covia.jar.sha256` from the release, check
the jar against the checksum, then run:

```sh
java -cp /path/to/<release>/covia.jar venue/src/test/java/covia/venue/VenueStoreFixture.java seed /absolute/path/to/NEW-baseline
```

For unfinished work, the command is `seed-unfinished`, or
`seed-unfinished-encrypted`, and the archive goes in `unfinished/`.

The generator itself checks that the jar is one of the published releases in
`VenueStoreFixture.RELEASES` (a new line's release is added there first), and
refuses an existing directory. It uses source-file mode so all venue classes
come from that release, and for finished work verifies both users before and after an
old-runtime restart. It writes the store, its `manifest.json` and the fixture
archive, `covia-<release>.zip`; a new line's archive is copied here and listed
above. Timestamps and
job/session IDs vary between generations; the manifest records those identifiers
and the resulting store hash. A newly generated store is not byte-identical to
the committed baseline and must not silently replace it.
