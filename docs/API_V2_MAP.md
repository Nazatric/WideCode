# The v1 to v2 map

WideCode used to launch upstream OpenCode 1.19.4 and speak its 1.x surface. It now launches this repository's engine
(`widecode-engine-linux-arm64`) and speaks only `/api/...`. This file is the map between the two, kept next to the
client that implements it (`android/app/src/main/java/app/ocmobile/api/{V2,V2Events,OpenCodeApi}.kt`) and checked by
`engine/packages/server/test/android-contract.test.ts`, which fails when the wire drifts from the fixtures the app is
tested against.

Nothing below is aspirational: every entry in the right-hand column is either exercised by that contract test or by
`android/app/src/test/java/app/ocmobile/api/V2ContractTest.kt`.

## Endpoints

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

## Where a v1 shape had no v2 equivalent

| 1.x | What happens now |
| --- | --- |
| `DELETE /session/:id/message/:mid` | v2 has no single-message delete. The app stages a revert to that message instead (`POST /api/session/:id/revert/stage`), which is the same user-visible outcome: the tail of the conversation goes away and the message becomes the prompt again. |
| `GET /session/:id/todo` | v2 keeps the plan on the last `todowrite` tool call. The app reads it from the message list rather than from a dedicated route. |
| `POST /session/:id/prompt_async` | v2 splits a turn into three calls, made in order: `POST /api/session/:id/model`, `POST /api/session/:id/agent`, `POST /api/session/:id/prompt`. |
| `PATCH /config` (whole document) | v2 is deliberately narrow: `PATCH /api/experimental/config` for settings, `PUT /api/experimental/mcp/:name` for MCP entries. The app never writes arbitrary keys. |
| `GET /global/event` (whole-state snapshots) | v2 streams fragments (`session.text.delta`, `session.tool.*`, ...). `api/V2Events.kt` replays them as the events the chat already consumed, and the end of a turn triggers one re-read of the durable log, so a superseded attempt leaves nothing behind and nothing is shown twice. |

## Auth

Every `/api/...` call uses HTTP Basic with the user `opencode` and the password the app generated once and sealed in
the Android Keystore (`OPENCODE_PASSWORD`, falling back to `OPENCODE_SERVER_PASSWORD`).
