# WideCode handoff

Android-only AI coding app built on the OpenCode v2 engine. This file is the state of the work: what is in the
repository, what is wired, what is verified, and what is next. Everything below is committed and pushed on
`arena/aa64e7a7-widecode`.

## What WideCode is

The app carries a headless `widecode-engine-linux-arm64` binary, installs it into a PRoot Ubuntu userland inside
`filesDir`, and talks to it over loopback HTTP as the `opencode` user (HTTP Basic auth, password generated once and
sealed in the Android Keystore). No desktop app, no Electron/Tauri, no Termux, no root, no PC.

```
android/                     the app (Kotlin, Compose, Material 3)
engine/                      fork of anomalyco/opencode v2 (`dev`), pruned, plus the Recovery engine
.github/workflows/ci-engine.yml     engine typecheck, lint, and recovery/streaming/restart suites
.github/workflows/build-android.yml linux-arm64 engine, debug APK + unit tests, tag release
.github/scripts/annotate.py         turns a red CI log into readable annotations
```

## Milestones

| Milestone | State | Evidence |
| --- | --- | --- |
| M0 upstream imports | **done** | `326dc18` (engine, MIT, `dev`), `8538db4` (android, MIT, `main`); `.git` stripped, licences kept, provenance in `engine/UPSTREAM.md` / `android/UPSTREAM.md` |
| M1 schema, protocol, classifier fixes | **done** | `d013cc4`: `schema/src/recovery.ts`, `schema/src/config/recovery.ts`, `session-error.ts` failureClass/recovery, `protocol/src/groups/recovery.ts`; #58043 (in-place credential rotation), #58794 (TPM vs context overflow), #59752 (structured codes before QUOTA_TEXT), #46692 (`chunkTimeoutMs`) |
| M2 recovery core | **done** | `d013cc4`: `packages/core/src/recovery/{index,classifier,store,health,fallback,network,policy,auth-recovery,orchestrator,reconcile}.ts`, SQLite `recovery_session_state` + `provider_health_state` |
| M3 wiring, routes, hooks, CI | **mostly done** | `0739953`: `/api/recovery/*` handlers, `Recovery.node` in the route graph, unconditional `installRestartContinuity` (#56313), `reconcileOnBoot` sweep, `Integration.connection.forceRefresh`, retry ceilings delegated to the policy, pre-flight compaction in the orchestrator, `plugin/src/effect/recovery.ts` hooks, `ci-engine.yml`. **Later wiring:** `SessionRunnerRetry` now publishes `recovery.retry_scheduled`, `recovery.paused_offline`, `recovery.auth_required`, and `recovery.exhausted` on the bus (covered by a test), so the phone learns about a decision at the moment it is taken; those events are part of the event manifest the global stream serves. **Event hop closed:** `Recovery.node` now depends on `Bus.node` and attaches the orchestrator's sink through `RecoveryOrchestrator.setEmit`, so every decision the orchestrator takes is relayed as a `recovery.*` bus event (`publish` maps the internal decision vocabulary onto the six schema events and drops fields an event does not declare); `Recovery.node` is part of the instance graph. **Not yet wired:** `runner/llm.ts` still drives the loop instead of `RecoveryOrchestrator` (so failover/compaction/credential refresh do not run inside a step yet), and `projector.ts`, `compaction.ts`, `execution/restart.ts` do not read `RecoverySessionState`. **Plugin hooks:** `recovery.onEvent` is live — `RecoveryObserver` (a global watcher registered with the server's application nodes) borrows the Location an event belongs to and hands it to that Location's `recovery.onEvent` hooks, never booting a Location just to deliver; `recovery.classify` is live too — the retry decision hands the built-in verdict to the hook and the attempt ceiling plus the published `failureClass` follow whatever verdict the hook leaves behind (a hook that throws leaves the built-in one standing); `recovery.beforeFallback` is live as of the failover wiring below: a spent step asks it which target to continue on, and may be vetoed or overridden. **Live in the runner:** the recovery services are handed to the retry policy by the runner's own layer. They used to be
looked up at run time, and an effect only sees services its layer *required* — so the entire recovery branch (policy,
health, network, the durable row) was inert in the server while its unit tests, which provide those layers directly,
stayed green. Anything added to the engine from here on must be threaded the same way: `RecoveryStore.node` and friends
are deps of `SessionRunner.node`, and `runStep` passes the resolved services into `SessionRunnerRetry.make`.

**Two ceilings are live:** a step fails an attempt whose provider goes silent for `chunkTimeoutMs` (45 s default) — a
stalled stream is a transport read failure, retryable while nothing was published — and a step that has spent
`maxElapsedMsPerStep` (180 s) on failures starts no further hop, however many targets its chain has. The two switching
ceilings are live as well: a provider that asks for a longer wait than `fastFallbackThresholdMs` (30 s) is left behind for
a ready target instead of holding the session for it, and with `pinFallbackForSession` the model a step moved to becomes
the session's model (published as `session.model_selected`, so the phone's header and the next turn follow it) rather than
lasting one step.

**Shared breaker:** every failure the runner judges to be about the target (outage, throttle, quota, model unavailable,
terminal auth) is recorded in `RecoveryHealth`, so the next step — in this session, another one, or a parallel subagent —
reads one verdict instead of re-proving the target dead; a step that completes on a target clears it. Failures that say
nothing about the target (a rejected request, an exhausted context) leave the breaker alone.

**Credential repair:** a `401` on an OAuth grant (the model's provider has an active `oauth` connection) is classified
`AUTH_RECOVERABLE`, renewed once through `Integration.connection.forceRefresh` and retried on the same target — shared by
every concurrent step through `RecoveryAuth`'s single-flight registry, so a fan-out on one expired token makes one call to
the identity provider. That retry repairs the failure and does not spend the target's budget; a renewal that fails marks
the row `PAUSED_NEEDS_USER` and ends the step asking for a human. Keys and external references stay terminal.

**Boot resume:** the restart sweep (`SessionRestart.resumeSuspendedSessions`, run by the managed server, `opencode serve`,
and the SDK host) now also sweeps `recovery_session_state` through `RecoveryReconcile`, releasing each row's session with
the same resume budget and restart notice as an orphaned claim. That sweep used to be a separate boot call that marked
rows `WAITING_RETRY` and resumed nothing; it now lives where the resume machinery is.

**Durable failover:** the decision is written to `recovery_session_state` (`SWITCHING_TARGET`, with the original and visited targets), so a step that was killed resumes on the target it had moved to and never walks back into one it left; the row is cleared when the step completes and marked `EXHAUSTED`/`PAUSED_NEEDS_USER` when it ends. **When recovery acts:** only after the provider's own retry policy is done with a target (`retry: false`). Its allowance
and its backoff are the shipped retry contract, and recovery never truncates them — it changes *which model* serves the
step, not how many times the same one is asked. A step with no other authorized target therefore behaves exactly as
before. The `session.retry` hook still has the last word on a proposal the provider policy made.

**Failover:** when that policy gives up, `SessionRunnerRetry` consults the same fallback resolver the orchestrator uses, publishes `recovery.model_switched`, and hands the chosen target back to the loop, which resolves it from the catalog and runs the rest of the step on it; capabilities the policy has not seen are described from the catalog and remembered |
| M4 rebrand + v2 API client | **done** | `4c59f67`: `applicationId com.widecode.android`, name WideCode, `widecode://connect`, `cl0udly` gone from code/assets/i18n, pet screens and emoji removed, Keystore secret store, Basic-auth recovery client, `Recovery` screen in Settings |
| M5 Android recovery surfaces + CI | **done** | `4c59f67`, `f752bd9`: `RecoveryRepository`, `AndroidNetworkMonitor`, `RecoveryWakeWorker`, `RuntimeEngineStrategy`/`ProotUbuntuEngine` (SHA-256 verified), `CrashLoopGuard`, `RecoveryStatusBanner`, `FallbackChainSettingsScreen`, `RecoveryNotificationManager`, JVM unit tests, three-job `build-android.yml` |
| M6 handoff | **this file** | |
| M7 extension layer (engine) | **done** | `de5a787`…`bedca40`: `core/src/extensions/{source,runtime,plan,catalog,registry,service}.ts`; `Source` union (`github`/`npm`/`pypi`/`remote`/`builtin`), install plans with absolute PRoot binaries, curated arm64 catalog (12 MCP, 8 skills), keyless Official MCP Registry client, approval state machine (`pending → installing → installed/failed/denied`) |
| M8 extension service, host and API | **done** | `81a9a96`, `ffde192`, `39a2145`, `935a990`: `extensions/host.ts` (apt/git/npm inside PRoot, MCP entry via `Mcp.Service`, skills copied from a checkout), `protocol/src/groups/extensions.ts` (7 routes), `server/src/handlers/extensions.ts`, agent tools `widecode_install_{mcp,skill,plugin}` behind the Allow/Deny gate, 44 core tests + 5 API tests |
| M9 Discover screen (android) | **done** | `2d0e439`: `data/Extensions.kt`, `data/Extensions` state shared through `extension.*` events, `ui/screens/DiscoverScreen.kt` (catalog, live registry, badges, "waiting for you", add-from-link), drawer and Settings rows |
| M10 phone files (A) | **done** | `7298ae4`: `data/PhoneFiles.kt` (three modes), `MANAGE_EXTERNAL_STORAGE` + legacy storage permissions, PRoot `--bind /mnt/phone` (read-only in Read & copy), `core/src/external-access.ts` enforcing the mode in `FileAccess.authorizeExternal`, `ui/screens/FilesScreen.kt`, 8 tests |
| M11 per-project MCP (fix) | **done** | `c3171f5`: a request carries its directory, approve/remove run inside that project's services (`LocationServiceMap`), the list adopts MCP servers already in `opencode.json` |
| M12a live MCP status + switch | **done** | `af79b2d`: `extensions.list` reports the engine's connection state per MCP (`connected/pending/disabled/failed/needs_auth` + reason), `extensions.toggle` connects or disconnects without uninstalling, registry results carry catalog badges, Discover rows carry the switch |
| M12b durable installs | **done** | `9aa7813`: `core/src/extensions/persist.ts` (comment-aware JSONC scanner, tolerant parser, entry merge) + `host.ts` writing `~/.config/opencode/opencode.jsonc` on install and removing the entry on uninstall; 11 tests over the cases that would eat a config |
| M12c SKILL.md preview | **done** | `0284de5`: `core/src/extensions/preview.ts` + `GET /api/extensions/skill`, capped 200 KB, 8 s timeout, failure-as-sentence; Discover sheet shows the text before Add; 10 unit tests + 1 API test |
| M14 v2 client port + engine runtime (A, B) | **done** | `ad3d674`: `api/V2.kt`, `api/V2Events.kt`, `OpenCodeApi` on `/api/...`, `EventHub` on `/api/event`, `RuntimeController` installing `widecode-engine` (release asset + `.sha256`, or a local file via `prefs.engineLocalPath`), upstream self-updater disabled, `android-contract.test.ts` + `V2ContractTest` |
| M15 Discover + Connectors fixed (C) | **done** | `197bfe7`: Connectors bounded at 8 s with a sentence per outcome (starting / unreachable / failed) and Try again / Start the engine; the switch writes `disabled` through `extensions.toggle`; Discover paints the shipped `res/raw/catalog.json` (generated from the engine's catalog, 12 MCP + 8 skills) before the engine answers, and tells "no match", "failed" and "loading" apart |
| M16 free-tier header guard (D1) | **done** | `63682ea`: `providerHeaders()` in `core/src/session/model-request.ts` is the single place the outbound headers are built; `free-tier-headers.test.ts` asserts the `opencode/` prefix survives any name, the client header stays `opencode`, every affinity header is present, and nothing in the tree names the app `widecode` |
| M17 signed release APK (E) | **done** | `21ff253` (+fix): keystore decoded from `ANDROID_KEYSTORE_BASE64` into `$RUNNER_TEMP`, the other three secrets passed as environment-backed Gradle properties, `:app:assembleRelease`, `apksigner verify` fails the job if a supplied keystore produced a debug-signed APK, artifacts `widecode-release-apk` + `apksigner.txt`, tag release publishes it |
| M18 MCP secrets in the Keystore (F1) | **done** | `data/ConnectorSecrets.kt`: values sealed with the phone's Keystore under `mcp.<server>.<NAME>`, handed to the engine only through the runtime MCP call (`PUT /api/experimental/mcp/:server`, which keeps its config in memory, not in the file), re-injected on every switch-on, counted — never named — in the row's subtitle; `ConnectorSecretsParseTest` covers the field's grammar |
| M19 per-step provisioning (F2) | **done** | engine `ExtensionService` record now carries `steps` (the plan's labels) and `step` (which is running); the Discover card shows "2 of 4 · apt-get install nodejs" plus a bar, and re-reads the records every 1.2 s while anything installs; engine test + `ExtensionProgressTest` |
| M20 skills.sh keyword search (F3) | **done** | `data/SkillSearch.kt` reads the one public endpoint (`GET https://skills.sh/api/search?q=…`, no token — the `/api/v1` ones want a Vercel OIDC token a phone cannot have), Discover grows a skills.sh section with one explicit button, and Add goes through the usual Allow card; `SkillSearchTest` pins the row shape, the drops and the install-count wording |
| M12 limit notification (E) | **done** | `47acc23`: `data/LimitNotice.kt` (high-priority, tap → chat), `prefs.autoSwitch` in Settings → Models, auto-switch keeps resending but the notification always says which model took over |

## The signed release APK that would not start (2026-12-09)

### What the numbers were

Run `48348875554` uploaded two APKs. Measured from the GitHub artifacts API (the artifact host is not reachable from
every sandbox, so these are the recorded sizes rather than a re-download):

| APK | artifact | inside (uncompressed) |
| --- | --- | --- |
| `widecode-debug-apk` | 19,316,356 B | 46.5 MB: 42.6 MB dex (15 files), res 2.4 MB, lib 328 KB, assets 581 KB |
| `widecode-release-apk` | 4,900,402 B | ~never measured — it did not survive long enough to matter |

The release APK was **4.8 MB against the debug build's 19.3 MB**, and it closed the moment it was opened on a phone. The
60 MB figure is the *installed* debug app (extracted native libraries, profile data and a dex set that is not optimized),
not the APK; the APK difference was 14.5 MB.

### The exact root cause

The only structural difference between the two builds was R8: `isMinifyEnabled = true` and `isShrinkResources = true`
in `buildTypes.release`, driven by a rules file with five `-dontwarn` lines, one `-keepclassmembers` and one Firebase
keep. CI reproduced that configuration exactly — inline, from the rules in force at `d86807f`, with `-printusage` —
and R8 reported what it had thrown away:

```
R8 removed 18537 classes under the shipped rules
  8633 × Compose runtime          1885 × Firebase / ML Kit registration
   545 × WorkManager (workers are instantiated from the class name in its database)
   447 × kotlinx.serialization (serializers are found through `$$serializer` by name)
   172 × the app's own classes     35 × OkHttp's platform lookup
     8 × AndroidX startup initialisers
```

`-keepclassmembers class app.ocmobile.** { *; }` keeps *members*; it does not keep the classes themselves, so 172 of the
app's own classes and 447 serialization classes were free to go, and so were the whole of WorkManager's worker plumbing
(which this app uses for `RecoveryWakeWorker`, woken from a class name stored in WorkManager's database), OkHttp's
platform lookup and AndroidX's startup initialisers. Whether the launch died in the serializer lookup, the WorkManager
initialiser, the OkHttp platform probe or one of the 172 app classes cannot be pinned further without the phone — which
is exactly why the crash screen below exists. What the 18,537 number establishes is that the configuration removed the
launch path's own plumbing, not that it trimmed dead code.

### The fix

* **Shrinking is off by default** (`isMinifyEnabled = false`, `isShrinkResources = false`), gated behind
  `-Pwidecode.minify=true` for a day when somebody can watch a minified build start on a real phone. `isDebuggable =
  false` is now stated outright. Commit `74003e6`.
* **`proguard-rules.pro` carries the complete keep set** that a minified build needs: every `ListenableWorker` subclass,
  the serialization plugin's generated `$$serializer`/`Companion` members, the app's entry points, OkHttp's platform
  implementations, Coil, the Firebase `ComponentRegistrar` constructor, plus the attributes a crash report needs. The
  rules are inert while shrinking is off and load-bearing the moment it is not.
* The new release APK measures **13.5 MB on disk, 35.7 MB uncompressed** (dex 31.7 MB across three files, res 2.4 MB,
  lib 328 KB, assets 594 KB) — about 5.8 MB smaller than debug for the same code, because release drops debug-only
  library variants, and no smaller than that because nothing is removed.

### Why it will not happen silently again

* **`apk_report.py`** runs in CI on both APKs and posts, as annotations and to the log: size, the split across dex / lib /
  res / assets / META-INF, the ten largest entries, whether AGP applied resource path shortening, and whether anything an
  install cannot start without is missing — the manifest, `classes.dex`, the four PRoot libraries, the shipped catalog
  (checked by *content*, `builtin:phone` and `leanrea`, because release renames `res/raw/catalog.json` to a short path),
  ELF magic in the PRoot chain, and the DEX descriptors for `OcApp`, `MainActivity`, `Graph`, `Prefs`,
  `RuntimeController`, `Json` and `OkHttpClient`. It fails the build on a miss.
* **The first version of that check was wrong**, and the record matters: it looked for `res/raw/catalog.json` by path and
  failed the release build, when AGP's resource path shortening (156 renamed entries in this APK) had simply moved it.
  Content checks replaced path checks; a size that looks right and a resource that is present under a name nobody greps
  for are the same trap from opposite sides.
* **A crash is no longer silent.** `BugReport` records the launch timestamp with the trace, and the next launch opens a
  "WideCode closed on launch" dialog with the trace, a Copy button and a one-tap bug report — but only when the crash was
  within five seconds of *that* launch (`isStartupCrash`, unit-tested), so a crash an hour into a session is not dressed
  up as a startup failure.
* CI runs the unit suite, treats a missing `:app:testReleaseUnitTest` task as a stated fact rather than a failure (AGP
  9.4.1 builds unit tests for the default test build type only), refuses to publish a debuggable release APK, and checks
  the signature with `apksigner verify --verbose`.
* `ReleasePackagingTest` holds the invariants as source: shrinking stays opt-in, the keep rules stay in the file, the
  manifest keeps `extractNativeLibs="true"`, and `jniLibs.useLegacyPackaging` stays on so PRoot's executables are
  extracted to disk.

Green run: **`48366436354`** (commit `9ab70b3`) — engine built, Kotlin compiled, unit tests pass, debug APK 19.0 MB,
release APK 13.5 MB, signature verified, both reports attached, `release / APK + engine` skipped as always on a branch.

## The v1 → v2 port (done)

The app used to launch upstream OpenCode 1.19.4 and speak its 1.x surface. It now launches **this** engine and speaks
v2 only. The whole port lives at one seam: `OpenCodeApi` sends `/api/...` and reads the responses through `api/V2.kt`,
which turns v2 JSON into the shapes the screens, cards, diff viewer and usage ring were written against. Function
signatures did not change, so the UI did not move while the wire under it was replaced.

### Endpoint map

| 1.x (gone) | v2 (now) |
| --- | --- |
| `GET /global/health` | `GET /api/info` |
| `GET /session?limit&search` | `GET /api/session?limit&search&archived=false&order=desc` |
| `POST /session` | `POST /api/session` (`title`, `location.directory`) |
| `GET/PATCH/DELETE /session/:id` | `GET/PATCH/DELETE /api/session/:id` (`archived`, `permissions`) |
| `POST /session/:id/fork` | `POST /api/session/:id/fork` |
| `POST /session/:id/summarize` | `POST /api/session/:id/compact` |
| `POST /session/:id/abort` | `POST /api/session/:id/interrupt` |
| `POST /session/:id/revert` / `unrevert` | `POST /api/session/:id/revert/stage` / `DELETE /api/session/:id/revert` |
| `DELETE /session/:id/message/:mid` | `POST /api/session/:id/revert/stage` (v2 has no single-message delete) |
| `GET /session/status` | `GET /api/session/active` |
| `GET /session/:id/message` | `GET /api/session/:id/message?order=asc` (`{data, cursor}`) |
| `GET /session/:id/diff` | `GET /api/session/:id/diff` |
| `GET /session/:id/todo` | — (the plan lives on the last `todowrite` call) |
| `POST /session/:id/prompt_async` | `POST /api/session/:id/model` + `/agent` + `/prompt` |
| `GET /permission`, `POST /permission/:id/reply` | `GET /api/permission/request`, `POST /api/session/:sid/permission/:id/reply` |
| `GET /question`, `POST /question/:id/reply` | `GET /api/form`, `POST /api/session/:sid/form/:id/reply` |
| `GET /config/providers`, `GET /provider` | `GET /api/model` + `GET /api/model/default` |
| `PUT /auth/:id`, `DELETE /auth/:id` | `POST /api/credential`, `DELETE /api/credential/:id` |
| `POST /provider/:id/oauth/*` | `POST /api/integration/:id/connect/oauth[/:attempt]` |
| `GET /config`, `PATCH /config`, `PATCH /global/config` | `GET /api/config`, `PATCH /api/experimental/config` (narrow), `PUT /api/experimental/mcp/:name` for MCP entries |
| `GET /agent`, `GET /command`, `GET /skill` | `GET /api/agent`, `/api/command`, `/api/skill` |
| `GET /mcp`, `POST /mcp/:name/connect` | `GET /api/mcp`, `POST /api/experimental/mcp/:name/{connect,disconnect}` |
| `GET /path`, `GET /project` | `GET /api/location`, `GET /api/project` |
| `GET /find/file`, `GET /file/content` | `GET /api/fs/find`, `GET /api/fs/read/*` |
| `GET /global/event` | `GET /api/event` |

### Events

v2 streams a turn as fragments. `api/V2Events.kt` replays them as the events the chat already consumes:
`session.text.{started,delta,ended}` → `message.part.updated` + `message.part.delta` + the authoritative part;
`session.reasoning.*` the same with `reasoning` parts; `session.tool.{input.started,called,success,failed}` → `tool`
parts with the state the cards read; `session.execution.*` → `session.status` busy/idle and a final `session.reload`,
which re-reads the durable log so a superseded or discarded attempt leaves no ghost text and nothing is duplicated;
`permission.*`, `form.*` → the same names the sheets use; `recovery.model_switched` → a `model-switched` part rendered
as an inline "Switched to …" row where the voice changed.

### Proof

- `engine/packages/server/test/android-contract.test.ts` boots the real server in-process, captures 21 route bodies
  (ids, clocks and paths masked) into `android/app/src/test/resources/v2/`, writes the app's offline catalog from the
  engine's own catalog, and **fails when the wire drifts** from the committed fixtures.
- `android/app/src/test/java/app/ocmobile/api/V2ContractTest.kt` reads those fixtures through the same translators the
  phone runs, plus v2-shaped messages (text + reasoning + tool), deltas, a superseded turn, a recovery handoff, a
  permission request, a retry, rule translation and prompt building.

## Extensions, phone files and limits: what is not done yet

- **Nothing skill-specific is durable yet.** An installed skill lives wherever its checkout went; there is no
  "skills are gone after a reset" story to tell for it, and no update check for a skill whose upstream moved.
- **Update banner (F).** `OcUpdater` already checks, downloads, health-tests on a spare port and swaps with a
  three-day `opencode.prev`, and `Updater` does the same for the APK. The dismissible on-launch banner is not written:
  today an available engine build surfaces in Settings → Server, not on the chat screen.
- **PRoot CLI refresh.** `runtime/*` installs the toolchain once; a later `radare2`/`jadx`/`Ghidra` version is only
  fetched by an install that asks for it. Nothing checks those for updates.
- **MCP secrets have one honest caveat.** They are sealed at rest and never written to `opencode.jsonc`, but while a
  connector is connected its server process is started with them in its environment, so they are in the engine's memory
  for that time. Disconnecting drops them; the store re-injects them on the next switch-on. A connector that was added
  before this existed keeps whatever the file already says until it is edited in the dialog once.

## Commits

The v2 port and everything after it, newest first (this branch; `git log --oneline` has the rest):

```
5fb9dbb fix(android): a step before the first and past the last both show the edge of the plan
8e4f62b feat: find a skill by keyword instead of browsing a fixed list of eight
fb82237 feat: a connector's secrets live in the Keystore, not in the config file
234236b feat: an install says which step it is on, and how many there are
2819b0a test(android): the two fixtures that are not objects, and a single session is not a list of one
14696f1 ci: a failing unit test reaches the annotations; docs: the v1 to v2 map on its own page
03d3e23 fix(android): the lane table is Fallback, not Profiles — saved setups already own that name
8d0f07f feat(android): the account and the guest answer in one chain
ccddf6a fix(android): the remaining v2 compile errors — imports, builders, constant order
ce11f7a fix(android): the connectors rewrite left a brace open, so nothing below it compiled
dd53ad3 docs: the handoff carries the v1 to v2 map and what is still open
21ff253 build(android): a release APK signed with the repository's own key
63682ea test(engine): a fork must not rebrand the headers the free tier depends on
197bfe7 fix(android): Discover and Connectors say what is happening instead of spinning
ad3d674 feat(android): the phone speaks /api/… — the v2 client port
```

Earlier work (engine, recovery, phone files, extensions):

```
c205c6a fix(engine): put the recovery engine in the runner's context, where it can act
cefdb05 feat(engine): keep a step's place in recovery across a process kill
27773d2 feat(engine): fail a spent step over to the next authorized target
714c11a feat(engine): let recovery.classify replace the retry decision's verdict
a3c3f47 feat(engine): fire recovery.onEvent from a bus observer
74ea045 feat(engine): relay every recovery decision onto the bus
29cb35c feat(android): a vector code mark instead of the cloud bitmap
cb9137c feat(core): publish the recovery decision from the retry path
d63769a docs: WIDECODE_HANDOFF.md
f752bd9 ci(android): upload the APK from the path it is actually written to
c9f17b3 fix(ci): no FORCE_COLOR for spawned children; restore the Flow import
b2e379e ci: one annotation helper, valid YAML, and a timeout that says what it saw
a0de6da fix(android): close a nested Kotlin comment; finish removing Route.Mascot
4b5b1e6 ci: put every failure line in one annotation; de-flake the command-login poll
63d849f fix(ai): a hostile Retry-After must classify, not throw
bd48b94 ci: surface failing test and Kotlin compiler lines as annotations
fd4f2b4 ci(engine): keep test output as an artifact when a suite fails
da04ba9 fix(ci): correct engine artifact path, restore TEAM_MEMBERS build input
4c59f67 feat(android): rebrand to WideCode and wire the recovery UI
0739953 feat(engine): server recovery routes, restart continuity, retry delegation, plugin hooks
d013cc4 feat(engine): recovery schema, protocol, classifier fixes, and core recovery engine
8538db4 chore: import upstream mistqkw/cl0udly-mobile into android/
326dc18 chore: import upstream anomalyco/opencode v2 into engine/
```

## Verified

Local (Bun 1.4.4/1.4.5, from the package directories, because upstream refuses to run tests from the root):

| Suite | Result |
| --- | --- |
| `packages/core` `test/recovery/` | 43 pass |
| `packages/core` recovery + runner-retry + credential + integration | 90 pass |
| `packages/ai` provider-error, recovery-classifier, http-timeout, executor, error-partial | 130 pass |
| `packages/server` `test/recovery-api.test.ts` | 7 pass |
| `packages/schema` / `protocol` / `plugin` | 105 / 17 / 38 pass |
| typecheck: all 23 retained packages | clean (core 1,156 files, server 545) |

CI (run `48348875554`, commit `5fb9dbb` — the head of this branch):
- `engine / linux-arm64`: **success** — aarch64 ELF, digest published next to it.
- `android / unit tests + debug APK`: **success** — Kotlin compiles, the JVM unit tests pass (v2 contract, the four
  WideCode suites, the two new ones), the debug APK is uploaded, and the release build runs through `assembleRelease`,
  `apksigner verify` (v2 scheme asserted) and upload. On a run without the keystore secrets the release APK is signed
  with the debug key by design, and the workflow says so instead of failing.
- `release / APK + engine`: skipped (only runs on `v*` tags).

Signing (Milestone E), as it stands today: `assembleRelease` runs on every build. Without the four secrets — a fork's
pull request — the release APK is signed with the debug key and the workflow prints that in the job; with
`ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` set as repository secrets, the keystore is
written to `$RUNNER_TEMP` for the length of the run and `apksigner verify --print-certs` must *not* print
`CN=Android Debug`, and the v2 scheme must verify, or the job fails. The APK and `apksigner.txt` are uploaded as
`widecode-release-apk` on every run, and the tag job publishes that APK rather than the debug one. No keystore has ever
been committed, and none is in this repository.

The failures that were fixed on the way are worth knowing about: they are recorded in the commit messages, and two of
them were real product bugs rather than CI noise — a schema validation throw inside the classifier for `Retry-After:
1e20`, and Kotlin's nested block comments swallowing a file.

## Not done (next steps, in order)

1. **Finish M3 wiring.** The event hop is done: the orchestrator's sink is attached to the server bus by
   `Recovery.node`, so every decision (retry scheduled, model switched, auth required, paused offline, exhausted,
   resolved) already reaches the global stream the Android client folds. What is left is the driver: `runner/llm.ts`
   still retries through `SessionRunnerRetry` rather than through `RecoveryOrchestrator.execute`, and the two now
   implement the same decisions twice. The capabilities the loop needs are in place — failover through the
   orchestrator's resolver and fallback chains, its per-target budgets, `recovery.classify` and
   `recovery.beforeFallback`, the four ceilings (`chunkTimeoutMs`, `maxElapsedMsPerStep`, `fastFallbackThresholdMs`,
   `pinFallbackForSession`), the shared breaker, `RecoveryAuth`'s single-flight refresh, and `RecoverySessionState`,
   which the runner reads at the start of a step (`recovery.getSession`) and writes before it switches target, so a
   step killed mid-failover resumes on the target it moved to with the abandoned targets still out of bounds. What
   `execute` still owns and the loop does not is the compaction pre-flight before a switch to a smaller-context target;
   the runner instead recovers an overflow after the fact through `SessionCompaction`. Closing M3 means making
   `execute` the driver (or deleting the duplication in it) rather than adding behaviour.
2. **`projector.ts` / `compaction.ts` / `execution/restart.ts` and `RecoverySessionState`.** `execution/restart.ts`
   already sweeps on boot and resumes through `reconcileOnBoot`; what is left is reading the row where a *decision*
   is taken: `compaction.ts` does not consult the active model's context limit from it, and the projector writes the
   session row without checking whether a resumed step is mid-recovery. Lower priority than the driver above, because
   the runner's own read covers the resume path.
3. **Mascot vocabulary.** The art is gone: `CloudUi.kt` (1,160 lines of pixel cloud, eyes, moods, petting, holiday
   outfits, a pixel sky) and the floating helper clouds are replaced by `MarkUi.kt`, which draws the launcher's own
   mark — a bracket pair around a slash — on every surface the mascot used to fill, and `HelperClouds.kt` came back as
   `HelperPanel.kt` because only its drawing was the mascot, not its helper card and permission panel. What is left is
   the words: `MascotLife.kt` still holds `MascotSignals` (written by the composer and the chat hub, read by nothing
   now), the holiday outfits nobody draws, the `mascotOn`/`mascotPersona` preferences, and the `"cloud"` look id that
   still names the default edition. Rename or delete them in one pass, once nothing renders the cloud.
4. **Source package rename.** `namespace`/Kotlin packages stay `app.ocmobile` so 33k lines compile untouched;
   `applicationId` is `com.widecode.android`. A mechanical move to `com.widecode.android` (with `R` imports) is safe
   once there is a slow CI job to verify it.
5. ~~**Signing.**~~ Done: the four keystore secrets are in Actions, `signingConfigs.release` reads them, and the
   `verify the signature` step fails the build if a supplied keystore still produces a debug certificate. `v1.0.0` is
   signed with that key and published.
6. **Instrumented tests.** The JVM tests cover folding, digests, crash-loop backoff, and auth encoding. The PRoot
   install path, `ServerService`, and the network monitor need `androidTest` on a device.

## The polish that was left after the crash fix (2026-12-09)

Green run with all three: [`48372856716`](https://github.com/Nazatric/WideCode/actions/runs/48372856716) — engine built,
Kotlin compiled, unit tests in both configurations, debug APK 19.0 MB, signed release APK 13.5 MB with the signature
verified and every required entry present in it. Commits: `4b22ba1` (records on disk), `c0aae71` (Ubuntu base recorded
and offered for refresh), `718ee88` (this section). The engine tests for the records change ran green on `4b22ba1`
(run `48369596875`).

Three things stood between the release build and calling it finished. All three are done; the reasoning is here
because two of them changed behaviour rather than fixing a crash.

**Installed skills survive the engine restarting.** A skill's files were always durable — `~/.config/opencode/skill/<name>`
inside the rootfs — but the *record* of the install lived in a `Ref` in `ExtensionService` and nowhere else. Every
engine restart emptied the phone's Discover list while the skill sat right there on disk, which reads as "it was never
installed", and reinstalling was the only answer available. The records are now written to
`~/.config/opencode/widecode-extensions.json` beside the config, on every change (install, deny, remove, adoption from
`opencode.json`). Missing file or a corrupt one means "empty", never a failed start: records are advisory, the files an
install wrote are the truth. Hosts with nowhere to write pass no `records` path and keep the previous in-memory
behaviour, which is what the other tests do. `service.test.ts` covers the round trip through two service instances and
the rubbish-file case.

**Ubuntu images now say which base they were made from.** The rootfs is unpacked once, 40 MB of operating system, and
then kept forever because it holds the person's projects, dev tools and skills. Nothing noticed when a later app release
shipped a newer Ubuntu base. The base digest is written into the image (`/.oc-rootfs`) at unpack time, and Settings
offers "Refresh Ubuntu" when it differs from `RuntimeController.ROOTFS_SHA`. It is only ever an offer: refreshing deletes
Ubuntu and everything in it. Images from before the stamp existed cannot be compared with anything, so they are adopted
as current instead of accused — a wrong "out of date" here costs somebody every project under `/root`.
`RootfsRefreshTest` pins all four answers.

**Update checks are throttled, and were already wired.** `Updates.lookOnLaunch` checks the engine at most every twelve
hours (`prefs.updateLookedAt`), `Updater.autoCheck` the APK at most every twelve hours (`prefs.updateCheckedAt`), both
off the main thread and neither while a remote server is in use. One line on Home says what is available; a dismissal is
remembered for that exact version only. Verified end to end rather than rewritten: `OcApp` calls `Updates.lookOnLaunch`,
`HomeScreen` renders `UpdateBanner`.

## 1.0.0: the release that makes setup possible at all (2026-12-10)

The app does not contain its engine. CI builds it, attaches it to a GitHub release, and first setup downloads
`releases/latest/download/widecode-engine-linux-arm64` with `.sha256` beside it. The repository had **no release and no
tag**, so that URL was a 404 in every build that was ever installed, and setup did exactly what the code said: unpacked
40 MB of Ubuntu, asked for the checksum, and stopped with `Could not read the engine checksum (404)`. Everything else
about the install had never run even once.

What changed:

- **`v1.0.0` is published** ([release](https://github.com/Nazatric/WideCode/releases/tag/v1.0.0), run
  [`48385604307`](https://github.com/Nazatric/WideCode/actions/runs/48385604307), all three jobs green). Assets:
  `widecode-engine-linux-arm64` 241,159,160 B, its `.sha256`, and `widecode-v1.0.0.apk` 14,198,429 B. Signed with the
  keystore from Actions, not the debug key. Notes live in `docs/releases/v1.0.0.md`, which the publish step uses when
  the file exists.
- **The message now describes the build, not the status code.** `EngineMessage.forStatus` turns 404 into "nothing has
  been published to install yet", and 401/403/429/5xx into "try again in a few minutes". The URL stays in the log.
- **Setup fails in seconds, not after 40 MB.** The checksum lookup moved ahead of the Ubuntu download, and is skipped
  entirely when the engine is already on disk, so resuming an install offline still works.
- **The account step stopped lying.** "Waiting for setup…" plus a spinner stayed on screen while the same screen said
  "Setup stopped"; now a stopped setup says "Setup stopped — retry below" with no spinner, and a choice already made
  continues by itself when setup succeeds instead of needing a second tap.
- **CI reports it.** A `what the app will download on first setup` step HEADs both release assets and prints a notice
  or a warning; on every run before the tag it read `no widecode-engine-linux-arm64 from the latest release (404)`.

Two things to know. The 241 MB engine download is the single largest thing setup does — it is the price of a
self-contained agent, and `bun build --compile` is where the size comes from. And anyone holding a CI APK from before
the tag cannot install `v1.0.0` over it, because CI-signed and keystore-signed APKs have different certificates; the
release notes say to uninstall first.

## 1.0.1: the first real-device report, and what each failure actually was (2026-12-08)

`v1.0.0` installed and set up for the first time on real phones, and the report was three critical failures plus six UI
faults. All nine are fixed on `arena/aa64e7a7-widecode`; the three critical ones are now proved against a **running
engine** in CI rather than against a mock.

**Released:** [`v1.0.1`](https://github.com/Nazatric/WideCode/releases/tag/v1.0.1), run
[`48481721204`](https://github.com/Nazatric/WideCode/actions/runs/48481721204), all four jobs green. Assets:
`widecode-v1.0.1.apk` 14,167,637 B (`sha256:e4f65ab5…d98756`, keystore-signed, `apksigner verify` clean),
`widecode-engine-linux-arm64` 241,159,160 B (`sha256:3aa0f22d…d05339`, stamped `1.0.1`), and its `.sha256`. Version
`1.0.1` / `versionCode 101`. Notes: `docs/releases/v1.0.1.md`.

### 1. "The engine did not return the new session" (chat, all models, Build and Plan)

`POST /api/session` answers `{"data": {"id": "ses_…", "location": {"directory": …}, …}}`. The client's `createSession`
read the body and looked for the session in an array (`body as? JsonArray` → first element), found an object instead,
and threw the sentence the screen showed. Nothing was ever wrong with the engine, the models or auth: the first call of
the first screen misread the envelope, and because `createSession` failed before the prompt, the sidebar stayed empty
too. `GET /api/session/:id/message` has the same `{data: [...]}` shape and had the same bug in `messages()`.

Fix: one reader, `app/ocmobile/api/V2.kt` — `rows()` for `{data: […]}`/bare arrays, `row()` for `{data: {…}}`/bare
objects — used by `createSession`, `getSession`, `fork`, `listSessions` and `messages`. The live contract test
(`android/app/src/test/java/app/ocmobile/live/LiveEngineContractTest.kt`) creates a session, lists it, prompts "hi" and
asserts the user's message is in the transcript.

### 2. Discover: Add MCP / Add SKILL / Read SKILL.md did nothing

Three faults on one button, in order of how they hid each other:

- **A dropped refresh.** `Extensions.refresh()` returned immediately when a read was already in flight. After an Add,
  the refresh that was supposed to surface the new "Waiting for you" card was the one dropped, and a read that never
  finished left `Loading` set forever, so every later refresh — installs, approvals, toggles — did nothing. It is a
  `Mutex` now.
- **An error nobody could see.** The sheet handed failures to the global toast, which a sheet drawn over the screen can
  cover. `EntrySheet` now owns its state: "Asking…" on the button, the exact sentence in the sheet, "Installed" for
  what is already there, `Read SKILL.md` inline (spinner, then the Markdown, or the fetch error), and on `pending` the
  sheet closes so the Allow card is not behind it.
- **A directory that had to exist.** The engine refuses a request whose `directory` does not exist; the app names
  `/root/chats`, which nothing created until a chat had been opened. `Extensions.chatDir()` creates it before every
  call. The engine side already falls back to its own cwd for an empty directory.

### 3. The `phone` connector switched itself back to disabled

Two faults, and the second survived the first:

- `builtin:phone` was planned like any npm server: a `config` entry on `:41337/mcp` with no token. The app's bridge is
  not that — it listens on 4097/4197 and wants `Authorization: Bearer <token>` — so the engine's connect attempt could
  only fail.
- The toggle then asked the MCP service to connect a server called `Phone` (the catalog's name) while the entry the
  app's bridge registers is called `phone`. The connect threw "no such server", the error was swallowed by
  `Effect.catch(() => Effect.void)`, and the handler returned no `status` at all — so the switch reported nothing and
  looked like it had snapped back on its own.

Fix: `plan.ts` gives the built-in phone no `config` and exports `BUILTIN_PHONE_PORT = 4097`; `host.ts` returns early
with "using the app's own bridge" instead of writing an entry; the toggle matches the configured server
case-insensitively (and by the source's own key for `builtin:phone`), connects *that* one and returns the engine's live
verdict; `Extensions.toggle` starts and registers `PhoneBridge` before asking the engine to connect; and
`ConnectorsScreen` prints the engine's `error`/`status` under the row instead of swallowing it.

When no entry exists at all the engine now answers `status: "failed"` with a sentence saying so, instead of an empty
answer — a switch that reports nothing is the bug. Verified with curl against a live engine on `:4712`: approve →
`installed`; toggle on with nothing configured → `failed` + "No MCP server named Phone is configured in this project…";
after `PUT /api/experimental/mcp/phone` (what `PhoneBridge` does) → `failed` + the real
`Version negotiation probe failed: ECONNREFUSED` (correct: no bridge in the sandbox); toggle off → `disabled`. The live
contract test's `switching on must report a connection state` assertion is what caught this: it failed on the first CI
run with the engine booted and green everywhere else.

### The six UI faults

- Error banner over the composer → `ToastHost` is top-centre under the top bar.
- `videcode` → the pixel wordmark is five columns per glyph; a four-column `w` is a `v`.
- Phone files said "Nothing on the phone is visible" after All-Files Access was granted → `PhoneFiles.status()` now
  says what the granted mode mounts, `binds()` creates the guest mount point (PRoot refuses a bind whose guest path is
  missing), and choosing a mode offers the one restart the bind needs.
- Heavy badges were hand-typed (`Playwright` wore "Needs JDK/Ghidra") → `badgesFor()` derives them from requirements;
  `chromium` is a real requirement with a Playwright install step, and the badge is `Heavy · Needs Chromium/Node`.
- Holiday countdown, cloud/Santa-hat icons, "OpenCode" in the sidebar and terminal look, "the little cloud" copy →
  gone. The launcher needed two changes, not one: the labels in `AppIcons` and then the mipmaps the manifest aliases
  actually point at, which still drew the winter cloud. `ic_fg_widecode` + `ic_mono_widecode` now back both entries,
  the two winter-only aliases (`IconCloudLightWinter`, `IconCloudDark`) are out of the manifest, and a saved icon id
  this release removed resolves to the default instead of enabling nothing.
- `OpenCode 0.0.0-detached-91` in Settings → the engine build stamps `versionName` (workflow step `read the app's
  version`), and `RuntimeController` only stores a version that is comparable with a release tag.

### Proof that this release is different from the last one

`build-android.yml` gained a `live-engine` job: it installs the engine, builds it for the runner, starts it on
`127.0.0.1:4711` with a password, waits for `/api/info`, and runs the app's own `OpenCodeApi` against it
(`:app:testDebugUnitTest --tests app.ocmobile.live.LiveEngineContractTest`). The tests skip without
`WIDECODE_LIVE_ENGINE_URL`, and the job then fails on purpose if the report shows zero tests or a skip, so a broken boot
cannot look like a green run. The release job now needs that job.

## 1.0.2: the second real-device report, sixteen faults (2026-12-08)

`v1.0.1` shipped, and the second real-device report found sixteen faults. One made the app unusable ("every send fails
with `Missing key at [\"model\"][\"id\"]`"), and most of the rest were the same shape as each other: a failure with no
reason on screen, or a state nobody could act on. All sixteen are fixed, and the ones that can be proved without a
phone are proved by tests — the model reference in particular is now checked twice, by a unit test and against a
running engine.

**Released:** [`v1.0.2`](https://github.com/Nazatric/WideCode/releases/tag/v1.0.2), run
[`48533069816`](https://github.com/Nazatric/WideCode/actions/runs/48533069816), all four jobs green (`engine`,
`apk`, `live-engine`, `release`). Assets: `widecode-v1.0.2.apk` 14,188,365 B,
`widecode-engine-linux-arm64` 241,224,696 B, and its `.sha256` (65 B). The asset host
(`release-assets.githubusercontent.com`) is not reachable from this environment, so the digests come from the release
job's own output rather than from a local download; the sizes above are the release API's.

**Version** `1.0.2` / `versionCode 102`. Tag `v1.0.2` → `a72b06f`. Notes: `docs/releases/v1.0.2.md`.

### The field name that failed every send

`POST /api/session/:id/model` takes `Model.Ref` = `{ id: Model.ID, providerID: Provider.ID, variant?: VariantID }`
(`engine/packages/schema/src/model.ts`). The app sent `{ providerID, modelID }` — the names a *message* reports — and
the engine answered 400 `Missing key at ["model"]["id"]`. Reproduced on a real engine with `curl` before any code
changed, and proved after it:

- `OpenCodeApi.ref()` builds the reference; `setSessionModel()` is the one request that sends it.
- `ModelRefTest` fails if the key is `modelID` again.
- `LiveEngineContractTest` switches a real session to a real model, then posts the old body to the same route and
  insists it is still a 400 naming `id` — so neither side can drift back unnoticed.

The three visible symptoms of that one bug — the toast, the orphaned empty chats, the picker that appeared not to
matter — are fixed separately, because each also had its own cause (below).

### What each fix actually was

1. **Model reference** → `api/OpenCodeApi.kt` (`ref`, `setSessionModel`); `promptAsync` sends it before the prompt.
2. **Orphaned empty sessions** → `ChatHub.discardIfEmpty()`: a session a failed send created is deleted again; a
   session with history is never touched. `HomeScreen.onSend` remembers the id it created and rolls it back.
3. **The 40-second popup** → send errors are per-session (`ChatHub.sendError`) and drawn as a dismissible banner directly
   above the composer in `ChatScreen`, clearing on navigation, on `×`, and after 15 s. The global toast host now uses
   `collectLatest` (two messages used to queue into a minute of something stuck) and a tap dismisses it.
4. **Model picker empty until Providers was visited** → `Catalog.refresh()` retries while the engine is still loading;
   the picker's empty state fetches when it opens and offers `Reload`; the copy says `Settings → WideCode → Providers`.
5. **`phone` snapping back** → `OpenCodeApi.mcpStatus()` read `row["status"]` as a *string*, but `/api/mcp` answers
   `{status: {status, error}}`. Every server was therefore "disabled" and the reason was discarded. Now the object is
   read, the error is kept, `connecting` shows as on, and the Connectors row shows the engine's reason. `PhoneBridge.start()`
   returns whether the port bound (it used to fail in silence) and the screen refuses to ask the engine to dial a port
   nobody is listening on.
6. **`+ Add connector` dropping the request** → inline validation, a busy state, and a re-read of `/api/mcp` after the
   two writes; a configuration the engine did not take is a sentence in the dialog.
7. **`Failed · source` with no reason** → the card shows the record's `message` and offers `Retry` / `Remove`; the
   catalog's Ghidra entry is now `github:samudoria/ghidra-headless-mcp` (PyGhidra in-process, `GHIDRA_INSTALL_DIR`
   supplied), because the old one cloned a Ghidra *extension* that needs a running GUI; the installer now installs a
   Python checkout with `uv` instead of running `npm install` on it; `builtin:phone` is seeded as installed, never
   offered as something to add.
8. **Plugins tab empty** → `PLUGINS` in the catalog (four real npm plugins, pure JavaScript); the skills.sh and MCP
   registry cards each have their own search field instead of reusing the catalog query.
9. **Blank skill sheet** → `GET /api/skill` carries no `content`; `Skills.readAt()` reads the `SKILL.md` the engine names,
   and an unreadable one is a sentence rather than an empty frame.
10. **Phone files not refreshing** → `ON_RESUME` observer re-reads `isExternalStorageManager()`; `RuntimeController.restartServer()`
    stops, waits for the process to be gone, then starts, so the new `--bind` is not racing the old process.
11. **`Install compilers` opening `(empty)`** → `installDevTools()` emits its command as the first line, reports a missing
    Ubuntu, and returns a code instead of throwing out of the composable's coroutine.
12. **Battery row** → live `isIgnoringBatteryOptimizations` status and `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` with
    the package uri, falling back to the exemption list and then app settings.
13. **Backup & move** → `Backup.exportTo()` with `ACTION_CREATE_DOCUMENT` (restore already used `ACTION_OPEN_DOCUMENT`),
    so the archive can go to a USB stick or a cloud folder, not only to `Download/OpenCode`.
14. **Sign-in wordmark** → the pixel canvas is 47 columns and its entry animation overshoots, so "widecode" arrived as
    `WidE`. Sign-in now shows `BrandLockup`: the drawn mark plus a Material wordmark.
15. **Memory / Agents** → an empty memory is a card with `Add memory` instead of a lone "You" dot; the agent's `Active`
    pill sits in a `Row` beside `Edit` instead of on top of it.
16. **Branding** → top-bar pill, `Settings → WideCode`, `WideCode account`, "Skills teach WideCode…", "WideCode can act on
    this phone", `Running · WideCode 1.0.2`, notification titles. `User-Agent: opencode/…` and `x-opencode-client` stay:
    they name the protocol, not the product.

### The contract test grew with the release

`LiveEngineContractTest` now also asserts: the model switch with the real reference (and a 400 for the old shape), a
prompt accepted with that reference, plugins in the catalog, the Ghidra entry's source and requirements, `phone`
installed without asking, and a connector that cannot connect carrying its reason in `/api/mcp`. The CI job already
fails when the report shows zero tests or a skip, so a broken boot cannot look green.

## Operational notes

- `targetSdk = 28` is intentional: PRoot executes binaries from `filesDir`, which Android forbids from API 29 up.
- `bun install --frozen-lockfile` works; `packages/cli/script/build.ts` needs `engine/.github/TEAM_MEMBERS` (committed)
  and, for the linux-arm64 target, names its artifact `dist/cli-linux-arm64/bin/opencode` (not `opencode-linux-arm64`).
- The Gradle build uses `gradle` from `gradle/actions/setup-gradle` (the repository has no `gradlew` script).
- GitHub's log-download host is not reachable from every environment; `.github/scripts/annotate.py` exists so a red run
  can be diagnosed through the API alone.
