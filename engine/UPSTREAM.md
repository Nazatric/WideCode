# Upstream provenance: `engine/`

This directory is a **fork-import** of [`anomalyco/opencode`](https://github.com/anomalyco/opencode) (branch `dev`), the
MIT-licensed OpenCode v2 coding agent. WideCode does **not** reimplement the engine; it vendors upstream verbatim and
adds a recovery subsystem on top.

| Field | Value |
| --- | --- |
| Upstream repository | `https://github.com/anomalyco/opencode` |
| Upstream branch | `dev` |
| Upstream version (`package.json`) | `2.4.6` |
| Import method | `git clone --depth 1 --single-branch --branch dev` then `.git` stripped |
| Upstream license | MIT — see `engine/LICENSE` (preserved verbatim) |
| Imported at commit date | 2026-12-08 |

## Pruned workspace packages

WideCode is **Android-only** and ships exactly one non-APK artifact (`widecode-engine-linux-arm64`). Upstream carries
desktop (Electron), web, marketing-site, TUI-component-library and Rust surfaces that are out of scope and whose bulk
would blow past the repository size budget. Those packages were **deleted outright** — no stub, no rewrite, no
reimplementation: anything widecode needs from upstream is the real upstream source.

Removed upstream directories (all out of scope for an Android-only, headless engine):

- `packages/desktop`, `packages/app`, `packages/session-ui`, `packages/gui-plugins`, `packages/data`, `packages/lab`,
  `packages/cli-rs`, `packages/plugins` is kept (see below), `services/site`, `services/data`, `services/files`,
  `services/legacy`, `services/update`, `salesforce`, `nix`, `flake.*`, `.github/` (upstream release automation for
  desktop/npm/docker/aur/homebrew — replaced by WideCode's Android-only workflows at the repository root).
- `packages/process-daemon` is a **Rust** crate (Cargo), not a TypeScript workspace; unused by any kept package.

Retained upstream packages (verbatim):

```
packages/ai  packages/cli  packages/client  packages/codemode  packages/core  packages/effect-drizzle-sqlite
packages/http-recorder  packages/httpapi-codegen  packages/identity  packages/latex  packages/locale
packages/merman  packages/nav-menus  packages/patchmark  packages/plugin  packages/plugin-browser
packages/plugins/{cloudflare-artifacts,figma,s3-artifacts,vercel-artifacts}  packages/protocol
packages/schema  packages/script  packages/sdk  packages/server  packages/simulation  packages/theme
packages/tui  packages/ui  packages/util
```

`packages/tui` + `packages/ui` are retained because `packages/cli` (the binary entrypoint used to produce
`widecode-engine-linux-arm64`) links them; `packages/ui` is retained because `packages/tui` declares it as a workspace
dependency.

## Root `package.json` edits

Only the following local edits were applied, each recorded in git history:

1. `name` → `widecode-engine`, `version` → `2.4.6-widecode.1`, description rebranded.
2. `workspaces.packages` → `["packages/*", "packages/plugins/*"]` (dropped the `services/*` and `packages/data/*`
   globs whose directories are pruned).
3. Removed scripts that referenced pruned directories: `dev:desktop`, `dev:web`, `dev:site`, and the `prepare`
   husky hook (this fork is a vendored subtree, not a git checkout).

Everything else — dependency catalogs, lockfile (`bun.lock`), patches, tsconfigs — is upstream and untouched.

## Keeping in sync with upstream

```sh
git clone --depth 1 --single-branch --branch dev https://github.com/anomalyco/opencode.git /tmp/opencode-upstream
# re-apply the pruning list above, then diff package-by-package against engine/
```
