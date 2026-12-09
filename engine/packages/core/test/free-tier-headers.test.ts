import fs from "node:fs/promises"
import path from "node:path"
import { describe, expect, test } from "bun:test"
import { App } from "../src/app.js"
import { providerHeaders } from "../src/session/model-request.js"

/**
 * The free-tier guard.
 *
 * OpenCode's gateway decides whether a request may use a free model by looking at who is asking: the `opencode/` prefix
 * of `User-Agent` and the `x-opencode-client` header. WideCode is a fork and the app's own name is "widecode", so a
 * rebrand at this spot is one careless edit away — and it would not fail a build, or a test, or a login. It would fail on
 * a user's phone as `429 FreeUsageLimitError` on the models they chose precisely because they cost nothing.
 *
 * These assertions are the tripwire.
 */

const details = { sessionID: "ses_1", projectID: "prj_1", affinity: "ses_1" }

describe("the client headers a provider call carries", () => {
  test("the user agent keeps the opencode prefix, whoever the fork is", () => {
    expect(providerHeaders(App.make(), details)["User-Agent"]).toStartWith("opencode/")
    // Even if a build is configured with the fork's own name, the prefix stays: the gateway matches on it.
    expect(providerHeaders(App.make({ name: "widecode", channel: "beta", version: "2.0.0" }), details)["User-Agent"])
      .toBe("opencode/beta/2.0.0/widecode")
  })

  test("the client header names the real default, not the fork", () => {
    expect(App.make().name).toBe("opencode")
    expect(providerHeaders(App.make(), details)["x-opencode-client"]).toBe("opencode")
  })

  test("the session headers the gateway uses for affinity are all present", () => {
    const headers = providerHeaders(App.make(), { ...details, parentID: "ses_parent" })
    expect(headers["x-opencode-session-id"]).toBe("ses_1")
    expect(headers["x-session-affinity"]).toBe("ses_1")
    expect(headers["X-Session-Id"]).toBe("ses_1")
    expect(headers["x-opencode-project"]).toBe("prj_1")
    expect(headers["x-opencode-parent-session-id"]).toBe("ses_parent")
  })

  test("no app configuration in this tree calls itself widecode", async () => {
    // A scan rather than a convention: the header builder is only safe while nothing configures the app name away from
    // opencode. Any `name: "widecode"` in a server or CLI entry point would be found here before it reaches a phone.
    const root = path.join(import.meta.dir, "../src")
    const offenders: Array<string> = []
    const walk = async (directory: string) => {
      for (const entry of await fs.readdir(directory, { withFileTypes: true })) {
        const full = path.join(directory, entry.name)
        if (entry.isDirectory()) {
          await walk(full)
          continue
        }
        if (!entry.name.endsWith(".ts") || entry.name.includes(".test.")) continue
        const text = await fs.readFile(full, "utf8")
        if (/name:\s*["']widecode["']/.test(text)) offenders.push(full)
      }
    }
    await walk(root)
    expect(offenders).toEqual([])
  })
})
