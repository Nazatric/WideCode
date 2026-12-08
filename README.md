# WideCode

An Android-only AI coding app. WideCode runs the [OpenCode](https://github.com/anomalyco/opencode) v2 engine **on the
phone**: the app carries a headless `widecode-engine-linux-arm64` binary, installs it into a PRoot Ubuntu userland, and
talks to it over loopback HTTP. No desktop app, no Electron, no Termux setup, no root, no PC required.

```
android/   the app (Kotlin, Jetpack Compose, Material 3)
engine/    the OpenCode v2 fork the app runs, with WideCode's recovery engine
```

## What is in this repository

| Path | What it is |
| --- | --- |
| `android/` | The Android client: PRoot runtime, foreground server service, chat UI, recovery UI. |
| `engine/` | Fork of `anomalyco/opencode` (`dev`), pruned to the packages the app needs, plus `Recovery`. |
| `.github/workflows/ci-engine.yml` | Typecheck, lint, and the recovery/streaming/restart test suites of the engine. |
| `.github/workflows/build-android.yml` | Three jobs: `widecode-engine-linux-arm64`, the debug APK, and a tag release. |
| `WIDECODE_HANDOFF.md` | Current state, commit map, test counts, and what is next. |

## Recovery engine

Android kills processes, radios drop, providers throttle, OAuth tokens expire, contexts overflow. The engine classifies
every provider failure into one of ten classes and decides, per class, whether to wait, retry, refresh a credential,
compact, fail over, pause offline, or stop and ask a person:

```
RATE_LIMIT_TRANSIENT  QUOTA_WINDOW_EXHAUSTED  BILLING_OR_HARD_QUOTA  AUTH_RECOVERABLE  AUTH_TERMINAL
PROVIDER_OUTAGE       MODEL_UNAVAILABLE       CONTEXT_EXHAUSTED      NETWORK_TRANSIENT INVALID_REQUEST_TERMINAL
```

The state is durable (SQLite `recovery_session_state`, `provider_health_state`), so a step paused when Android killed
the app resumes when it comes back, and a provider that is cooling down stays cooling down across restarts.

| Route | Purpose |
| --- | --- |
| `GET /api/recovery/health` | Circuit state, failures, cooldown expiry per target; device connectivity |
| `POST /api/recovery/health/reset` | Clear one target's cooldown (or all) |
| `GET/PUT /api/recovery/policy` | Read/replace the effective policy |
| `POST /api/recovery/network-state` | The app reports `ConnectivityManager` state |
| `POST /api/recovery/session/:id/resume` | Resume a step that was parked for the user |

Every request authenticates as the `opencode` user with HTTP Basic auth; the password is generated once and sealed in
the Android Keystore (`SecretStore`), then handed to the engine as `OPENCODE_PASSWORD`.

## Building

```sh
# engine: the one non-APK artifact
cd engine && bun install --frozen-lockfile
cd packages/cli && OPENCODE_TARGET=linux-arm64 bun run script/build.ts --skip-web-ui

# app
cd android && gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

CI does both (`.github/workflows/build-android.yml`). `targetSdk = 28` is intentional: PRoot executes binaries from
`filesDir`, which Android forbids from API 29 up.

## Licensing

WideCode is MIT. `android/LICENSE` (from `mistqkw/cl0udly-mobile`) and `engine/LICENSE` (from `anomalyco/opencode`) are
preserved verbatim, with provenance in `android/UPSTREAM.md` and `engine/UPSTREAM.md`.
