import { describe, expect, test } from "bun:test"
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { ExtensionService, type ExtensionService as ES } from "@opencode/core/extensions/service"
import { Effect } from "effect"

type Call = { readonly what: string; readonly detail?: unknown }

function harness(options: { readonly fail?: string } = {}) {
  const calls: Call[] = []
  const progress: string[] = []
  const handler: ExtensionService.HandlerShape = {
    install: (plan, report) =>
      Effect.gen(function* () {
        calls.push({ what: "install", detail: { kind: plan.kind, name: plan.name, steps: plan.steps.map((step) => step.id) } })
        for (const step of plan.steps) {
          yield* report(step.label, "ok")
          progress.push(step.id)
        }
        if (options.fail) return yield* Effect.fail(new Error(options.fail))
        calls.push({ what: "applied", detail: plan.config ?? plan.directory ?? plan.entry ?? null })
      }),
    remove: (kind, name) => Effect.sync(() => void calls.push({ what: "remove", detail: { kind, name } })),
  }
  return { handler, calls, progress }
}

const run = <A, E>(effect: Effect.Effect<A, E, ExtensionService.Service>, handler: ExtensionService.HandlerShape) =>
  Effect.runPromise(
    Effect.gen(function* () {
      const service = yield* ExtensionService.Service
      return yield* effect
    }).pipe(Effect.provide(ExtensionService.layer({ handler }))),
  )

/** The same, with the list kept in a file, so a second run can be shown to remember the first. */
const runWithRecords = <A, E>(
  effect: Effect.Effect<A, E, ExtensionService.Service>,
  handler: ExtensionService.HandlerShape,
  records: string,
) =>
  Effect.runPromise(
    Effect.gen(function* () {
      const service = yield* ExtensionService.Service
      return yield* effect
    }).pipe(Effect.provide(ExtensionService.layer({ handler, records }))),
  )

describe("ExtensionService", () => {
  // Installing is code execution on the phone: nothing runs until a person taps Allow, whoever asked for it.
  test("an agent's request waits as pending, with what it will cost", async () => {
    const { handler, calls } = harness()
    const plain = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        return yield* service.request({ source: "github:LaurieWired/GhidraMCP", kind: "mcp" })
      }),
      handler,
    )
    expect(plain.state).toBe("pending")
    expect(plain.id).toBe("mcp:ghidra-mcp")
    expect(plain.permissions).toEqual([])
    // the plan's own notes are the reason shown on the card
    expect(plain.message).toContain("package.json")
    expect(calls).toEqual([])
  })

  test("approval runs the plan and leaves it installed", async () => {
    const { handler, calls, progress } = harness()
    const result = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        const record = yield* service.request({ source: "npm:@modelcontextprotocol/server-github", kind: "mcp" })
        return yield* service.approve(record.id)
      }),
      handler,
    )
    expect(result.state).toBe("installed")
    expect(result.message).toBe("Connected")
    expect(calls[0]).toMatchObject({ what: "install", detail: { kind: "mcp", name: "server-github", steps: ["node"] } })
    expect(progress).toEqual(["node"])
    // the applied entry is the plan's, so what runs is what the card promised
    expect(calls[1]).toMatchObject({ what: "applied", detail: { type: "local", command: ["/usr/bin/npx", "-y", "@modelcontextprotocol/server-github"] } })
  })

  test("a dependency that fails leaves the record failed with the reason, not a spinner", async () => {
    const { handler } = harness({ fail: "apt-get: could not resolve archive.ubuntu.com" })
    const result = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        const record = yield* service.request({ source: "pypi:mcp-server-fetch", kind: "mcp" })
        return yield* service.approve(record.id)
      }),
      handler,
    )
    expect(result.state).toBe("failed")
    expect(result.message).toContain("archive.ubuntu.com")
  })

  test("denying keeps the record and never runs the work", async () => {
    const { handler, calls } = harness()
    const denied = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        const record = yield* service.request({ source: "https://mcp.example.com/mcp" })
        return yield* service.deny(record.id)
      }),
      handler,
    )
    expect(denied.state).toBe("denied")
    expect(calls).toEqual([])
  })

  test("an unknown id is a NotFound, not a silent no-op", async () => {
    const { handler } = harness()
    const failure = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        return yield* service.approve("mcp:nothing")
      }).pipe(Effect.flip),
      handler,
    )
    expect(failure._tag).toBe("Extensions.NotFound")
  })

  test("a source WideCode cannot read says why, before anything is created", async () => {
    const { handler } = harness()
    const failure = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        return yield* service.request({ source: "gitlab.com/owner/repo" })
      }).pipe(Effect.flip),
      handler,
    )
    expect(failure._tag).toBe("Extensions.InvalidSource")
    expect(failure.message.length).toBeGreaterThan(0)
  })

  test("without an installer the service refuses instead of pretending", async () => {
    const failure = await Effect.runPromise(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        const record = yield* service.request({ source: "npm:foo" })
        return yield* service.approve(record.id)
      }).pipe(Effect.provide(ExtensionService.layer()), Effect.flip),
    )
    expect(failure._tag).toBe("Extensions.Unavailable")
  })

  test("removal goes through the installer and forgets the row", async () => {
    const { handler, calls } = harness()
    const rows = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        const record = yield* service.request({ source: "npm:opencode-plugin-foo", kind: "plugin" })
        yield* service.approve(record.id)
        yield* service.remove(record.id)
        return yield* service.list()
      }),
      handler,
    )
    // The plugin is gone; the built-in phone bridge is still there, because it is not something removal can take away.
    expect(rows.map((row) => row.id)).toEqual(["mcp:phone"])
    expect(calls.some((call) => call.what === "remove")).toBe(true)
  })

  test("an MCP already in opencode.json shows up in the list, marked as installed", async () => {
    const { handler } = harness()
    const rows = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        yield* service.adopt("phone", "builtin:phone")
        return yield* service.list()
      }),
      handler,
    )
    expect(rows).toHaveLength(1)
    expect(rows[0]).toMatchObject({ id: "mcp:phone", state: "installed", catalog: "Phone" })
  })

  test("the record carries the provisioning steps, and the running one, so the card can count", async () => {
    const { handler } = harness()
    const first = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        return yield* service.request({ source: "github:LaurieWired/GhidraMCP", kind: "mcp" })
      }),
      handler,
    )
    // The plan is where the steps come from: a first install of a Java runtime is several commands on a slow phone.
    expect(first.steps.length).toBeGreaterThan(0)
    expect(first.step).toBe(0)
    expect(first.steps.every((label) => label.length > 0)).toBe(true)
    const installing = await run(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        const record = yield* service.request({ source: "github:LaurieWired/GhidraMCP", kind: "mcp" })
        return yield* service.approve(record.id)
      }),
      handler,
    )
    // Every step the installer reports belongs to the plan, so the count never runs past the plan's length.
    expect(installing.step).toBeLessThanOrEqual(first.steps.length)
  })

  // A skill's files were always on disk; the record of them was not, so every engine restart showed an empty list and
  // the phone read that as "nothing is installed". This is that bug, checked through a real second process.
  test("an installed skill is still installed after a restart", async () => {
    const dir = mkdtempSync(join(tmpdir(), "widecode-extensions-"))
    const records = join(dir, "widecode-extensions.json")
    const first = await runWithRecords(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        const record = yield* service.request({ source: "anthropics/skills@leanrea", kind: "skill" })
        return yield* service.approve(record.id)
      }),
      harness().handler,
      records,
    )
    expect(first.state).toBe("installed")
    expect(readFileSync(records, "utf8")).toContain(first.id)

    // A fresh service instance — what a restarted engine is — must already know about it.
    const seen = await runWithRecords(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        return yield* service.list()
      }),
      harness().handler,
      records,
    )
    expect(seen.map((item) => item.id)).toContain(first.id)
    rmSync(dir, { recursive: true, force: true })
  })

  test("a corrupt list is an empty list, never a failed start", async () => {
    const dir = mkdtempSync(join(tmpdir(), "widecode-extensions-"))
    const records = join(dir, "widecode-extensions.json")
    writeFileSync(records, "{ this is not the array it expects")
    const seen = await runWithRecords(
      Effect.gen(function* () {
        const service = yield* ExtensionService.Service
        return yield* service.list()
      }),
      harness().handler,
      records,
    )
    // The app's own bridge is the one thing that is always there: it needs no install, so it is listed from the first
    // start rather than offered as something to add.
    expect(seen.map((item) => item.id)).toEqual(["mcp:phone"])
    rmSync(dir, { recursive: true, force: true })
  })

  test("the approval event carries the permissions and the weight the card shows", () => {
    const event = ExtensionService.approvalEvent("mcp:ghidra", {
      id: "mcp:ghidra",
      kind: "mcp",
      name: "ghidra",
      source: "github:LaurieWired/GhidraMCP",
      catalog: "GhidraMCP",
      state: "pending",
      permissions: ["all_files"],
      downloadMb: 645,
      heavy: true,
      steps: ["apt-get install openjdk-21-jdk", "download GhidraMCP"],
      step: 0,
      directory: "",
      message: "Installing",
      updatedAt: 0,
    }, "the agent asked to install GhidraMCP")
    expect(event).toMatchObject({ kind: "mcp", name: "ghidra", permissions: ["all_files"], heavy: true, downloadMb: 645 })
  })
})
