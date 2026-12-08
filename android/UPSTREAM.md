# Upstream provenance: `android/`

This directory is a **fork-import** of [`mistqkw/cl0udly-mobile`](https://github.com/mistqkw/cl0udly-mobile), an
MIT-licensed Android-only OpenCode client. WideCode reuses its proven on-device runtime (Termux `libproot.so` + Ubuntu
24.04 PRoot bootstrap), its foreground `ServerService`, its chat timeline and Compose theme, then rebrands and extends it.

| Field | Value |
| --- | --- |
| Upstream repository | `https://github.com/mistqkw/cl0udly-mobile` |
| Upstream branch | `main` |
| Import method | `git clone --depth 1 --single-branch` then `.git` stripped |
| Upstream license | MIT — see `android/LICENSE` (preserved verbatim) |
| Imported at commit date | 2026-12-08 |

Upstream package namespace was `app.ocmobile`; WideCode moves to `com.widecode.android`. The import commit is a
byte-for-byte copy of upstream `main`; all rebranding lands in subsequent commits so the provenance diff stays auditable:

```sh
git diff <import-commit>..HEAD -- android/   # every WideCode change to the fork
```
