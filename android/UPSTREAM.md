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

## WideCode changes on top of the fork

| Area | Change |
| --- | --- |
| Identity | `applicationId = com.widecode.android`, app name `WideCode`, `widecode://connect` deep link. The Kotlin source package and `namespace` stay `app.ocmobile` so the 33k-line upstream tree keeps compiling without a mass rename; the installed identity, data directory, and FileProvider authority are WideCode's. |
| Branding | `cl0udly` → `WideCode` throughout code, assets (`brain/WideCode-brain.js`), i18n tables, and UI; the GitHub links point at `Nazatric/WideCode`. |
| Removed | The cloud-pet screens (`MascotRoom`, `MascotSettings`), the petting counter, the mascot settings rows, and the emoji glyphs in status text. Ambient pixel-art drawing in `CloudUi.kt` is retained because the chat surfaces reference it; replacing it with vector branding is a follow-up. |
| Secrets | The engine password moved from plaintext `SharedPreferences` to `SecretStore` (Android Keystore, AES-GCM), with migration on read. |
| Recovery | New `app.ocmobile.widecode.*` packages: wire models, API client, price-free state folding, repository, notifications, `AndroidNetworkMonitor`, `RecoveryWakeWorker`, `CrashLoopGuard`, `RuntimeEngineStrategy`/`ProotUbuntuEngine` with SHA-256 verification, `RecoveryStatusBanner`, `FallbackChainSettingsScreen`, and the `Recovery` screen reachable from Settings. |
| CI | The nested `.github/workflows/release.yml` was replaced by the repository-level `build-android.yml` (engine, APK, tag release), because GitHub only reads workflows at the repository root. |
