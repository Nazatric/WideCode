import fs from "node:fs/promises"
import path from "node:path"
import { expect } from "bun:test"
import { Effect } from "effect"
import { tmpdir } from "../../core/test/fixture/tmpdir"
import { it } from "../../core/test/lib/effect"
import { ServerFetch } from "../src/fetch"

/** A fresh server over a throwaway global directory, with no network access, matching the on-device configuration. */
const server = Effect.gen(function* () {
  const tmp = yield* Effect.acquireDisposable(Effect.promise(() => tmpdir("widecode-recovery-api-")))
  const global = path.join(tmp.path, "global")
  const project = path.join(tmp.path, "project")
  yield* Effect.promise(() => fs.mkdir(global))
  yield* Effect.promise(() => fs.mkdir(project))
  const handler = yield* ServerFetch.make({
    app: { channel: "dev", version: "test" },
    database: { path: ":memory:" },
    config: { directory: global, claude: false },
    fs: { filewatcher: false },
    models: { fetch: false },
  })
  const call = (method: string, url: string, body?: unknown) =>
    Effect.promise(async () => {
      const request = new Request(new URL(url, "http://opencode.local"), {
        method,
        ...(body === undefined
          ? {}
          : { headers: { "content-type": "application/json" }, body: JSON.stringify(body) }),
      })
      const response = await handler(request)
      const text = await response.text()
      return { status: response.status, body: text === "" ? undefined : (JSON.parse(text) as unknown) }
    })
  return { call, project }
})

it.live("reports provider health and the effective recovery policy", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const health = yield* call("GET", "/api/recovery/health")
    expect(health.status).toBe(200)
    expect(health.body).toMatchObject({ online: true, targets: [] })

    const policy = yield* call("GET", "/api/recovery/policy")
    expect(policy.status).toBe(200)
    expect(policy.body).toMatchObject({
      enabled: true,
      fastFallbackThresholdMs: 30_000,
      maxElapsedMsPerStep: 180_000,
      chunkTimeoutMs: 45_000,
      maxAttemptsPerTarget: { rateLimit: 5, outage: 3, network: 6, auth: 1 },
    })
  }),
)

it.live("replaces the policy at runtime", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const updated = yield* call("PUT", "/api/recovery/policy", {
      enabled: false,
      fallbackChains: { "*": [{ providerID: "google", modelID: "gemini" }] },
      chunkTimeoutMs: 10_000,
    })
    expect(updated.status).toBe(200)
    expect(updated.body).toMatchObject({ enabled: false, chunkTimeoutMs: 10_000 })
    const read = yield* call("GET", "/api/recovery/policy")
    expect(read.body).toMatchObject({ enabled: false, chunkTimeoutMs: 10_000 })
  }),
)

it.live("pauses recovery when the device reports it is offline, and wakes it on reconnect", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const offline = yield* call("POST", "/api/recovery/network-state", { online: false, metered: true })
    expect(offline.status).toBe(200)
    expect(offline.body).toMatchObject({ online: false, metered: true, paused: true })
    const health = yield* call("GET", "/api/recovery/health")
    expect(health.body).toMatchObject({ online: false })

    const online = yield* call("POST", "/api/recovery/network-state", { online: true })
    expect(online.body).toMatchObject({ online: true, paused: false })
  }),
)

it.live("clears cooldowns through the health reset route", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const reset = yield* call("POST", "/api/recovery/health/reset", {})
    expect(reset.status).toBe(204)
    const target = yield* call("POST", "/api/recovery/health/reset", { targetKey: "anthropic/claude:" })
    expect(target.status).toBe(204)
  }),
)

it.live("answers 404 for a session that has no paused recovery", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const response = yield* call("POST", "/api/recovery/session/ses_missing/resume")
    expect(response.status).toBe(404)
  }),
)

it.live("rotates a credential's value in place without changing its id (#58043)", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const created = yield* call("POST", "/api/credential", {
      integrationID: "anthropic",
      label: "work key",
      value: { type: "key", key: "sk-old" },
    })
    expect(created.status).toBe(200)
    const id = (created.body as { data: { id: string } }).data.id

    const rotated = yield* call("PATCH", `/api/credential/${id}`, {
      value: { type: "key", key: "sk-new" },
    })
    expect(rotated.status).toBe(204)

    const list = yield* call("GET", "/api/credential")
    const entries = (list.body as { data: Array<{ id: string; label: string; value: { key: string }; active: boolean }> })
      .data
    const entry = entries.find((item) => item.id === id)
    // Same credential: same id, same label, same active selection, new secret.
    expect(entry).toMatchObject({ id, label: "work key", active: true, value: { type: "key", key: "sk-new" } })

    // A label-only patch still works and leaves the secret alone.
    const relabel = yield* call("PATCH", `/api/credential/${id}`, { label: "renamed" })
    expect(relabel.status).toBe(204)
    const after = yield* call("GET", "/api/credential")
    expect(
      (after.body as { data: Array<{ id: string; label: string; value: { key: string } }> }).data.find(
        (item) => item.id === id,
      ),
    ).toMatchObject({ label: "renamed", value: { key: "sk-new" } })
  }),
)

it.live("rejects a credential patch that changes nothing", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const created = yield* call("POST", "/api/credential", {
      integrationID: "openai",
      value: { type: "key", key: "sk-old" },
    })
    const id = (created.body as { data: { id: string } }).data.id
    const empty = yield* call("PATCH", `/api/credential/${id}`, {})
    expect(empty.status).toBe(400)
    const missing = yield* call("PATCH", "/api/credential/cred_missing", { value: { type: "key", key: "sk" } })
    expect(missing.status).toBe(400)
  }),
)
