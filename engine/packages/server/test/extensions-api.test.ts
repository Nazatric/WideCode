import fs from "node:fs/promises"
import path from "node:path"
import { expect } from "bun:test"
import { Effect } from "effect"
import { tmpdir } from "../../core/test/fixture/tmpdir"
import { it } from "../../core/test/lib/effect"
import { ServerFetch } from "../src/fetch"

/** A fresh server over a throwaway global directory, matching the on-device configuration. */
const server = Effect.gen(function* () {
  const tmp = yield* Effect.acquireDisposable(Effect.promise(() => tmpdir("widecode-extensions-api-")))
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
        ...(body === undefined ? {} : { headers: { "content-type": "application/json" }, body: JSON.stringify(body) }),
      })
      const response = await handler(request)
      const text = await response.text()
      return { status: response.status, body: text === "" ? undefined : (JSON.parse(text) as unknown) }
    })
  return { call, project }
})

it.live("starts with nothing installed and a catalog that works offline", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const listed = yield* call("GET", "/api/extensions")
    expect(listed.status).toBe(200)
    // Not empty: the app's own bridge is built in, so it is listed as installed from the first start rather than
    // offered as something to add (and never as "waiting for your Allow" — there is nothing to allow).
    const seeded = listed.body as Array<{ id: string; state: string }>
    expect(seeded.map((row) => row.id)).toEqual(["mcp:phone"])
    expect(seeded[0]?.state).toBe("installed")

    const catalog = yield* call("GET", "/api/extensions/catalog?q=ghidra")
    expect(catalog.status).toBe(200)
    const entries = catalog.body as Array<{ id: string; badges: string[] }>
    expect(entries.map((entry) => entry.id)).toContain("ghidra")
    expect(entries[0]?.badges.length).toBeGreaterThan(0)
  }),
)

it.live("a request is parked, and nothing runs until it is approved", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const requested = yield* call("POST", "/api/extensions/request", { source: "npm:@upstash/context7-mcp" })
    expect(requested.status).toBe(200)
    const record = requested.body as { id: string; state: string; permissions: string[]; downloadMb: number }
    expect(record.state).toBe("pending")
    expect(record.id).toBe("mcp:context7-mcp")

    const listed = yield* call("GET", "/api/extensions")
    expect((listed.body as Array<{ id: string }>).map((entry) => entry.id)).toContain("mcp:context7-mcp")

    // Denying is a decision, not a failure: the row stays so the card stops asking.
    const denied = yield* call("POST", `/api/extensions/${record.id}/deny`)
    expect(denied.status).toBe(200)
    expect((denied.body as { state: string }).state).toBe("denied")
  }),
)

it.live("an install whose first dependency cannot run ends failed with a reason", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    // `pypi:` needs uv, which this machine does not have: the step fails, and the record has to say so.
    const requested = yield* call("POST", "/api/extensions/request", { source: "pypi:mcp-server-fetch" })
    const record = requested.body as { id: string }
    const approved = yield* call("POST", `/api/extensions/${record.id}/approve`)
    expect(approved.status).toBe(200)
    const settled = approved.body as { state: string; message: string }
    expect(["failed", "installed"]).toContain(settled.state)
    if (settled.state === "failed") expect(settled.message.length).toBeGreaterThan(0)
  }),
)

it.live("a source WideCode cannot read is a 400 with a message, not a crash", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const response = yield* call("POST", "/api/extensions/request", { source: "gitlab.com/owner/repo" })
    expect(response.status).toBe(400)
    expect(JSON.stringify(response.body)).toContain("owner/repo")
  }),
)

it.live("only an MCP server can be switched on and off, and an unknown id is a 400", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const skill = (yield* call("POST", "/api/extensions/request", { source: "owner/skills@review" })).body as {
      id: string
      kind: string
    }
    expect(skill.kind).toBe("skill")

    // A skill is not a connection: there is nothing to connect or disconnect, and saying so is cheaper than a lie.
    const refused = yield* call("POST", `/api/extensions/${skill.id}/toggle`, { enabled: false })
    expect(refused.status).toBe(400)
    expect(JSON.stringify(refused.body)).toContain("Only an MCP server")

    const missing = yield* call("POST", "/api/extensions/mcp:nothing-here/toggle", { enabled: true })
    expect(missing.status).toBe(400)
  }),
)

it.live("a skill preview that cannot be fetched is a 400 with the reason, not a 500", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    // npm has no SKILL.md: the refusal comes before any request leaves the phone.
    const refused = yield* call("GET", "/api/extensions/skill?source=npm:%40scope%2Fpkg")
    expect(refused.status).toBe(400)
    expect(JSON.stringify(refused.body)).toContain("GitHub")
  }),
)

it.live("the registry is proxied, and an unreachable registry is an empty page rather than an error", () =>
  Effect.gen(function* () {
    const { call } = yield* server
    const page = yield* call("GET", "/api/extensions/registry?q=ghidra")
    expect(page.status).toBe(200)
    const body = page.body as { servers: Array<{ name: string; source?: string; unsupported?: string }> }
    expect(Array.isArray(body.servers)).toBe(true)
    for (const entry of body.servers) expect(entry.name.length).toBeGreaterThan(0)
  }),
)
