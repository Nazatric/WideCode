import fs from "node:fs/promises"
import path from "node:path"
import { expect } from "bun:test"
import { Effect } from "effect"
import { tmpdir } from "../../core/test/fixture/tmpdir"
import { it } from "../../core/test/lib/effect"
import { ServerFetch } from "../src/fetch"

/**
 * The contract between this engine and the Android client.
 *
 * The app reads v2 JSON with hand-written translators (`android/.../api/V2.kt`), and a translator that quietly stops
 * matching the wire is worse than a loud failure: a chat opens empty, a tool card loses its output, a permission sheet
 * shows a blank pattern. These fixtures are captured from a live server built from this tree and committed under the
 * Android unit-test resources, where `V2ContractTest` reads them through the same code the phone runs.
 *
 * Regenerate after an intentional wire change:
 *
 *     cd engine/packages/server && UPDATE_FIXTURES=1 bun test test/android-contract.test.ts
 *
 * Then look at the diff: every changed field is a field the phone will see.
 */

const FIXTURES = path.join(import.meta.dir, "../../../../android/app/src/test/resources/v2")

/**
 * The catalog the app can show before the engine answers.
 *
 * `Discover` paints from this file, so it is never empty while the local server boots; the live catalog replaces it once
 * it arrives. It is written by this test from the shipped catalog, so the offline copy cannot drift from what the
 * engine would have offered.
 */
const SHIPPED = path.join(import.meta.dir, "../../../../android/app/src/main/res/raw/catalog.json")

/** Ids, clocks and the machine's own paths change on every run; they are the one a fixture cannot pin. */
const VOLATILE = new Set(["pid", "hostname", "projectID", "subpath", "directory", "tmp", "urls", "id", "sessionID", "messageID"])

function normalize(value: unknown, key = ""): unknown {
  if (VOLATILE.has(key)) return "<m>"
  if (Array.isArray(value)) return value.map((item) => normalize(item))
  if (value && typeof value === "object") {
    return Object.fromEntries(
      Object.entries(value as Record<string, unknown>)
        .sort(([a], [b]) => a.localeCompare(b))
        .map(([name, item]) => [name, normalize(item, name)]),
    )
  }
  if (typeof value === "string" && value.startsWith("/")) return "<path>"
  if (typeof value === "string") {
    if (/^(ses|msg|per|frm|evt|prt|work|prj|loc)_[A-Za-z0-9]+$/.test(value)) return "<id>"
    if (/^\d{4}-\d\d-\d\dT/.test(value)) return "<time>"
  }
  if (typeof value === "number" && value > 1_600_000_000_000) return "<ts>"
  return value
}

const server = Effect.gen(function* () {
  const tmp = yield* Effect.acquireDisposable(Effect.promise(() => tmpdir("widecode-android-contract-")))
  const global = path.join(tmp.path, "global")
  const project = path.join(tmp.path, "project")
  yield* Effect.promise(() => fs.mkdir(global))
  yield* Effect.promise(() => fs.mkdir(project))
  const handler = yield* ServerFetch.make({
    app: { channel: "dev", version: "contract" },
    database: { path: ":memory:" },
    config: { directory: global, claude: false },
    fs: { filewatcher: false },
    models: { fetch: false },
  })
  const call = (method: string, url: string, body?: unknown) =>
    Effect.promise(async () => {
      const request = new Request(new URL(url, "http://opencode.local"), {
        method,
        ...(body === undefined ? {} : { headers: { "content-type": "application/json" }, body: JSON.stringify(body) }),
      })
      const response = await handler(request)
      const text = await response.text()
      return { status: response.status, body: text === "" ? undefined : (JSON.parse(text) as unknown) }
    })
  return { call, project }
})

const routes: ReadonlyArray<{ name: string; method: string; url: (project: string) => string; body?: unknown }> = [
  { name: "info", method: "GET", url: () => "/api/info" },
  { name: "location", method: "GET", url: () => "/api/location" },
  { name: "project", method: "GET", url: () => "/api/project" },
  { name: "config", method: "GET", url: () => "/api/config" },
  { name: "agents", method: "GET", url: () => "/api/agent" },
  { name: "commands", method: "GET", url: () => "/api/command" },
  { name: "skills", method: "GET", url: () => "/api/skill" },
  { name: "models", method: "GET", url: () => "/api/model" },
  { name: "default-model", method: "GET", url: () => "/api/model/default" },
  { name: "credentials", method: "GET", url: () => "/api/credential" },
  { name: "integrations", method: "GET", url: () => "/api/integration" },
  { name: "mcp", method: "GET", url: () => "/api/mcp" },
  {
    name: "extensions",
    method: "GET",
    url: (project) => `/api/extensions?directory=${encodeURIComponent(project)}`,
  },
  { name: "catalog", method: "GET", url: () => "/api/extensions/catalog" },
  { name: "sessions-empty", method: "GET", url: () => "/api/session?limit=200&order=desc" },
  {
    name: "session-create",
    method: "POST",
    url: () => "/api/session",
    body: { title: "A new chat" },
  },
  { name: "active", method: "GET", url: () => "/api/session/active" },
  { name: "permissions", method: "GET", url: (project) => `/api/permission/request?location[directory]=${encodeURIComponent(project)}` },
  { name: "forms", method: "GET", url: (project) => `/api/form?location[directory]=${encodeURIComponent(project)}` },
  {
    name: "fs-list",
    method: "GET",
    url: (project) => `/api/fs/list?path=.&location[directory]=${encodeURIComponent(project)}`,
  },
]

it.live("the Android fixtures still match what this engine sends", () =>
  Effect.gen(function* () {
    const { call, project } = yield* server
    const update = process.env.UPDATE_FIXTURES === "1"
    const captured: Record<string, unknown> = {}
    for (const route of routes) {
      const answer = yield* call(route.method, route.url(project), route.body)
      expect([200, 204].includes(answer.status)).toBe(true)
      captured[route.name] = normalize(answer.body ?? null)
    }
    // The offline catalog: ids, names and badges as shipped, unmasked because every one of them is stable.
    const catalog = yield* call("GET", "/api/extensions/catalog")
    expect(catalog.status).toBe(200)
    const shipped = `${JSON.stringify(catalog.body, null, 2)}\n`
    if (update) {
      yield* Effect.promise(() => fs.mkdir(path.dirname(SHIPPED), { recursive: true }))
      yield* Effect.promise(() => fs.writeFile(SHIPPED, shipped))
    } else {
      const committed = yield* Effect.promise(() => fs.readFile(SHIPPED, "utf8").catch(() => undefined))
      expect({ shippedCatalog: committed === shipped }).toEqual({ shippedCatalog: true })
    }

    // A session's messages and its detail view are the two shapes the chat decodes on every open.
    const created = yield* call("POST", "/api/session", { title: "Contract chat" })
    const sessionID = (created.body as { data: { id: string } }).data.id
    captured["session-get"] = normalize((yield* call("GET", `/api/session/${sessionID}`)).body ?? null)
    captured["messages-empty"] = normalize((yield* call("GET", `/api/session/${sessionID}/message?limit=200&order=asc`)).body ?? null)

    yield* Effect.promise(() => fs.mkdir(FIXTURES, { recursive: true }))
    for (const [name, body] of Object.entries(captured)) {
      const file = path.join(FIXTURES, `${name}.json`)
      if (update) {
        yield* Effect.promise(() => fs.writeFile(file, `${JSON.stringify(body, null, 2)}\n`))
        continue
      }
      const committed = yield* Effect.promise(() => fs.readFile(file, "utf8").catch(() => undefined))
      expect({ fixture: name, missing: committed === undefined }).toEqual({ fixture: name, missing: false })
      expect({ fixture: name, body }).toEqual({ fixture: name, body: JSON.parse(committed ?? "null") })
    }
  }),
)
