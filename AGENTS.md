# Covia

Covia's runtime: venues host operations, invoking one creates a job run by an
adapter, and agents, assets and user state live in Convex lattices. The
normative specs are the COGs in covia-docs (`docs/protocol/cogs/`);
`venue/docs/` holds the implementation design of each subsystem.

## Layout

| Path | Contents |
|------|----------|
| `covia-core/` | Grid client library and shared types (`Asset`, `Job`, `Operation`, `Venue`, `Status`), constants in `covia.api` (`Fields`, `Abilities`), auth strategies, `VenueHTTP` |
| `venue/` | The venue runtime, built as `venue/target/covia.jar` (main class `covia.venue.MainVenue`); guide in `venue/AGENTS.md`, design docs in `venue/docs/` |
| `covia-sql`, `covia-telegram`, `covia-discord`, `covia-whatsapp`, `covia-slack`, `covia-sonnylabs`, `covia-documents`, `covia-speech`, `covia-claude-code`, `covia-kubernetes`, `covia-python-adapter` | Optional venue modules: shaded `-module.jar`s loaded through config, not in `covia.jar` |
| `covia-python/` | Java FFM bridge to embedded CPython |
| `workbench/` | Shared Swing components (`covia.gui.markdown`, `covia.gui.components`) and a REPL demo |
| `skills/` | Claude Code and Codex skills (see Skills) |
| `deploy/` | Operator guide, Caddyfile, Docker and cloud deployment |
| `dev/` | Gitignored personal configs and scratch files |

Dependency versions are in the root `pom.xml`.

## Build and run

- JDK 25 (recommended; 21 to 24 builds and runs with a startup warning, but is
  not maintained) and Maven 3.7+. Never test on JDK 25 before
  25.0.3: JDK-8370887 fires virtual-thread timeouts tens of seconds late, so
  jobs stall and tests fail. The build warns on one; `-Dcovia.jdk.check=ERROR`
  (CI and release) fails it.
- `mvn clean install` builds everything and runs the default tests
  (`-DskipTests` skips them); `mvn test -pl venue` tests one module.
  `covia.jar` is assembled in `install`, not `package`.
- While `convex.version` is a `-SNAPSHOT`, run `.github/scripts/install-convex.sh`
  first: it installs the Convex commit pinned by `convex.commit`.
- Heavy tests are opt-in: `-Dcovia.tests.durability=true` (forks JVMs) and
  `-Dcovia.tests.integration=true` (components working together, external
  services included); see `BUILD.md`.
- Never kill a running `mvn test`: it orphans venue JVMs. Let it finish, and
  stop a stray venue JVM only by its `jps` PID.
- In a worktree, build with `-pl <module> -am`: sibling SNAPSHOTs may be
  missing from `~/.m2`, and installing them overwrites what other checkouts
  build against. Rebuild `covia.jar` there with
  `mvn -pl venue -am install -DskipTests -Dmaven.install.skip=true`.
- A test that fails locally but passes on CI may be running on unreleased
  Convex: a local Convex `mvn install` overwrites the released jars in
  `~/.m2`. Compare their sha1 with Maven Central; `-Dmaven.repo.local=<dir>`
  gives a CI-equivalent run.
- Run a venue with `java -jar venue/target/covia.jar [config]`.
  `local-dev.json` is two ephemeral venues (8080, 8081); a personal
  persistent config goes under `dev/` (venue-setup skill).

## Branches and deploys

`develop` is for fast iteration (default tests, direct pushes) and deploys the
dev venue venue-test. `qa` takes published develop commits by pull request
(merge commit only) for heavy tests and prereleases, then deploys QA venues 3/4;
`master` takes releases by pull request from qa and deploys stable venues 1/2.
QA has no independent commits: change develop first, then promote it by PR.
Workflow definitions must reach default branch develop first.
See [BUILD.md](BUILD.md#development-and-qa) for promotion, acceptance and deployment.

## Conventions

- **Upstream first:** before adding a fix or abstraction, check the
  dependency's API at the version in use and prefer it. When a capability is
  missing, ask upstream rather than building a competing workaround here.
- **Packages:** `covia.<module>.<feature>`.
- **Constants:** fixed strings (field names, abilities, statuses) are shared
  constants in `covia.api.Fields`, `covia.api.Abilities` and
  `covia.grid.Status`, interned in their declaration. Never inline
  `Strings.intern` or `Strings.create` for a fixed string in logic;
  `Strings.create` is for dynamic strings.
- **Data:** persistent values use the Convex `ACell` types (`AMap`,
  `AVector`, `Index`).
- **Clean values inside:** tidying (trimming, a `0x` prefix) happens only
  where external input arrives. Internal values and config are in their exact
  format and are used as they are, never re-normalised; tests hold that
  invariant.
- **Jobs:** every job operation goes through `engine.jobs()`.
- **API contracts are defined in docs:** every externally used API contract
  is defined in the relevant design doc or COG, in terms its callers can see,
  and the code implements it. Internal types and components never appear in a
  contract or decide its answers.
- **Message wording lives in constants:** a refusal or error message is built
  from a constant on the class that owns it (`VenueAuthenticator.Reason`,
  `Auth.KEY_ALREADY_BOUND`). No test fails on a change of wording: it compares
  with that constant or checks a definite expectation, such as that a
  non-empty message exists.
- **Expected failures are typed:** a failure a caller can cause or act on is a
  `CoviaException` subtype whose message says what failed and why, raised
  where that is known; library exceptions are wrapped where they are called.
- **Faults are reported by their scope:** anything else is a fault of the
  scope it escapes (an adapter running an operation, a tool call, the venue
  handling a request). That scope logs it once at ERROR and reports it as its
  own failure, naming whose code it was and the exception's type, never its
  text (`FaultException.within`); outer scopes pass the report on. An
  `IllegalArgumentException` escaping an adapter is that adapter's fault. See
  `venue/docs/ERRORS.md`.
- **Checks return reasons:** a check returns `null` when it passes and a
  human-readable reason when it does not (`CapabilityChecker.allows`,
  `UcanJwtValidator.Validation`, `VenueAuthenticator.Verdict`), so the reason
  reaches the caller unchanged.
- **Tests:** JUnit 6; fixtures and rules are in `venue/AGENTS.md` (Testing).
  A passing build prints nothing but Maven's `[INFO]`, `[WARNING]` and
  `[ERROR]` lines: a test that provokes an ERROR log wraps it in
  `TestLogs.quiet` in an `@Isolated` class.
- **Lattice reads are consistent:** once a CAS commits, every thread reads the
  write. A flaky agent test is a timing assumption or a lifecycle race; never
  add a read-after-write retry.
- **CHANGELOG:** one short headline per change, optionally with `(#issue)`.
  List what operators and API users see (operations, abilities, config keys,
  REST, MCP and A2A behaviour, modules), never Java API changes.
- **Naming embedders:** [Tau](https://github.com/covia-ai/tau), our open-source
  personal agent, is the exemplar of building on Covia: name and link it
  wherever an example helps. Any other embedder is named only if it is public,
  as GetMine is. A requirement is stated as Covia's own, never as an embedder's
  need, and nothing says what an embedder's project should do.

### Adding a New Adapter

`venue/docs/ADAPTERS.md` is the canonical contract: `AAdapter`, configuration,
catalog publication, `AdapterState`, capabilities, lifecycle, module packaging
and required tests. Operation metadata is covered there and in
`venue/docs/OPERATIONS.md`; the adapter tables are in `venue/docs/REFERENCE.md`.

## Where things are documented

- `venue/AGENTS.md`: venue architecture, guidelines, and testing; adapter and API tables in `venue/docs/REFERENCE.md`.
- `venue/docs/`: one design doc per subsystem, among them `ADAPTERS.md`,
  `JOBS.md`, `UCAN.md`, `AUTH.md`, `PERSISTENCE.md`, `SKILLS.md`,
  `AGENT_LOOP.md`, `EMBEDDING.md`, `GRID_LATTICE_DESIGN.md` (lattice layout,
  defined in code by `covia.lattice.Covia`) and `CONFIG.md` (operator
  reference). `venue/docs/adapters/` holds the design of a single adapter,
  such as `PYTHON.md`.
- `BUILD.md`: builds, QA and releases. `DX_PLAN.md`: experience roadmap for
  developers using Covia. `deploy/README.md`: the operator guide.

## Skills

Skills live in `skills/` (tracked). Each `SKILL.md` describes itself, so no
list is kept here. Claude Code reads them through `.claude/skills`, and Codex
and Antigravity through `.agents/skills`, gitignored junctions made once per
checkout:

```bash
# Windows (from the covia root)
cmd /c "mklink /J .claude\skills skills"
cmd /c "mklink /J .agents\skills skills"

# macOS / Linux
ln -s ../skills .claude/skills
ln -s ../skills .agents/skills
```

Invoke one as `/<name>` in Claude Code or `$<name>` in Codex. `.mcp.json`
and `.claude/settings.json` are tracked; local overrides go in
`.claude/settings.local.json`.

## Java code intelligence

`.claude/settings.json` enables Anthropic's `jdtls-lsp` plugin, which gives
Claude Code definitions, references, call hierarchy and diagnostics from
Eclipse JDT LS. It needs a `jdtls` command on PATH: the Homebrew and AUR
packages provide one, and on Windows a `jdtls.cmd` containing
`python <jdtls>\bin\jdtls --jvm-arg=-Xmx2G %*` works. Definitions inside
dependency jars come back empty, and workspace symbol search finds a class by
name but not a method.

Each session starts its own server the first time it edits a Java file or
queries the LSP, and keeps it until the session ends. With that heap cap a
server that has run for a while holds about 2.2 GB of private memory, even
when Windows pages it out while idle; without one it grows past 3 GB. The
server compiles into the modules' `target/` folders as Eclipse does and Maven
reuses those classes, so a test failing with `Unresolved compilation problem`
means a source does not compile; `mvn clean` clears it.

jdtls keeps its workspace in a folder named after the launch folder's name
(`jdtls-<sha1 of the name>` under `%APPDATA%\jdtls`, `~/.cache/jdtls` or
`~/Library/Caches/jdtls`). Every session launched from one checkout shares it,
including a session that then enters a worktree; a session started in its own
worktree gets its own. Sharing breaks it in two ways: a worktree's modules
imported there replace the checkout's, whose files then report as a
"non-project file" with no definitions or references; and two servers on it
at once can leave it unloadable, so the LSP tool times out during
initialisation. Deleting the folder while no server uses it clears both.
