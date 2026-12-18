# `.agents/` — Shared agent workspace config

Codex CLI, the Codex IDE extension, and Antigravity read this repo's agent
skills from `.agents/skills/`. Claude Code reads the same skills from
`.claude/skills/`. Both are local links to the canonical, tracked `skills/`
directory at the repo root — skills are authored once and shared by every tool.

The links are gitignored, so each checkout creates its own:

```bash
# Windows (from covia root)
cmd /c "mklink /J .agents\skills skills"

# macOS / Linux
ln -s ../skills .agents/skills
```

Without it, Codex and Antigravity will not discover workspace skills. Nothing
else in this directory is tracked.

Agent instructions for this repo live in [`AGENTS.md`](../AGENTS.md) (and
[`venue/AGENTS.md`](../venue/AGENTS.md) for the venue module) — the
tool-agnostic sources of truth, with `CLAUDE.md` delegating via `@AGENTS.md`.
