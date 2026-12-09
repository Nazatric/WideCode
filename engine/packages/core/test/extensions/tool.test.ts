import { describe, expect, test } from "bun:test"
import { ExtensionTool } from "@opencode/core/extensions/tool"
import type { ExtensionService } from "@opencode/core/extensions/service"

const record = (state: ExtensionService.State): ExtensionService.Extension => ({
  id: "mcp:context7-mcp",
  kind: "mcp",
  name: "context7-mcp",
  source: "npm:@upstash/context7-mcp",
  catalog: "Context7",
  state,
  permissions: [],
  steps: [],
  step: 0,
  directory: "",
  updatedAt: 0,
  downloadMb: 60,
  heavy: false,
  message: "",
  updatedAt: 0,
})

describe("ExtensionTool", () => {
  // The model reads this sentence, so it has to be true: a pending request is not an installed server, and a model that
  // says otherwise will tell the user a tool exists that it cannot call.
  test("a pending install says the user still has to approve it", () => {
    const message = ExtensionTool.installed(record("pending"))
    expect(message).toContain("Waiting for the user to approve")
    expect(message).toContain("nothing is installed")
  })

  test("an installed one says so plainly", () => {
    expect(ExtensionTool.installed(record("installed"))).toBe("context7-mcp: installed")
  })

  test("a denial is reported as a denial, not as a failure", () => {
    expect(ExtensionTool.installed(record("denied"))).toBe("context7-mcp: denied")
  })
})
