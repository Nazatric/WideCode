import { describe, expect, test } from "bun:test"
import { Extensions } from "@opencode/core/extensions/index"

describe("Extensions.Catalog", () => {
  // The catalog ships in the APK: it has to be useful with the network off, and every entry has to be installable by
  // the same path a pasted source takes.
  test("every entry's source is something the installer can read", () => {
    for (const entry of Extensions.Catalog.ALL) {
      const parsed = Extensions.Source.parse(entry.source)
      if (Extensions.Source.isFailure(parsed)) throw new Error(`${entry.id}: ${parsed.reason}`)
      expect(Extensions.Source.key(parsed).length).toBeGreaterThan(0)
    }
  })

  test("every entry says whether it runs on this phone", () => {
    for (const entry of Extensions.Catalog.ALL) expect(entry.badges.length).toBeGreaterThan(0)
    const ghidra = Extensions.Catalog.byId("ghidra")
    expect(ghidra?.kind === "mcp" ? ghidra.badges : []).toContain("Heavy · Needs JDK/Ghidra")
    expect(Extensions.Catalog.byId("rea")?.name).toContain("REA")
    expect(Extensions.Catalog.byId("phone")?.kind).toBe("mcp")
  })

  test("the reverse-engineering stack the handoff promises is in the catalog", () => {
    const names = Extensions.Catalog.MCP.map((entry) => entry.id)
    expect(names).toEqual(expect.arrayContaining(["rea", "ghidra", "r2mcp", "context7", "github", "filesystem", "fetch", "sqlite", "playwright", "sequential-thinking"]))
    // One Ghidra entry, and it is one that can actually start on a phone: Ghidra in-process through PyGhidra. The
    // repository the old entry cloned is a Ghidra *extension* that needs a running GUI with its plugin loaded, so it
    // installed and then never connected.
    const ghidra = Extensions.Catalog.byId("ghidra")
    expect(ghidra?.kind === "mcp" ? ghidra.source : "").toBe("github:samudoria/ghidra-headless-mcp")
    expect(ghidra?.kind === "mcp" ? ghidra.environment : undefined).toEqual({ GHIDRA_INSTALL_DIR: "/opt/ghidra" })
    const skills = Extensions.Catalog.SKILLS.map((entry) => entry.source)
    expect(skills).toEqual(expect.arrayContaining(["github:aicodeking/leanrea", "github:vercel-labs/agent-skills", "github:anthropics/skills", "github:coderabbitai/skills"]))
  })

  test("the Plugins tab has plugins in it, and every one of them is an installable npm package", () => {
    // The tab was empty because nothing ever answered for `kind: "plugin"`. An empty tab is indistinguishable from a
    // broken screen, so the catalog has to carry a few real ones.
    const plugins = Extensions.Catalog.search({ kind: "plugin" })
    expect(plugins.length).toBeGreaterThanOrEqual(3)
    for (const entry of plugins) {
      expect(entry.kind).toBe("plugin")
      expect(Extensions.Source.parse(entry.source).kind).toBe("npm")
      // A plugin is planned as the npm entry the engine loads; if that throws, the Add button cannot work.
      expect(() => Extensions.Plan.planPlugin(Extensions.Source.parse(entry.source) as Extensions.Source.Source, {})).not.toThrow()
    }
    expect(plugins.map((entry) => entry.id)).toEqual(expect.arrayContaining(["dcp", "magic-context", "subagent-statusline", "unicorn"]))
  })

  test("search narrows by words, kind and category", () => {
    expect(Extensions.Catalog.search({ query: "ghidra" }).length).toBeGreaterThanOrEqual(1)
    expect(Extensions.Catalog.search({ query: "ghidra", kind: "mcp" }).map((entry) => entry.id)).toContain("ghidra")
    expect(Extensions.Catalog.search({ kind: "skill" }).every((entry) => entry.kind === "skill")).toBe(true)
    expect(Extensions.Catalog.search({ category: "reverse-engineering" }).map((entry) => entry.id)).toContain("r2mcp")
    expect(Extensions.Catalog.search({ query: "nothing-like-this" })).toEqual([])
  })

  test("an installed source is recognised again, so the list shows its badge and description", () => {
    expect(Extensions.Catalog.match("npm:rea-agents")?.id).toBe("rea")
    expect(Extensions.Catalog.match("  NPM:REA-AGENTS ")?.id).toBe("rea")
    expect(Extensions.Catalog.match("npm:something-else")).toBeUndefined()
  })

  test("an unknown source still gets an honest badge", () => {
    expect(Extensions.Catalog.badgesFor("https://mcp.example.com/mcp")).toEqual(["Remote HTTP"])
    expect(Extensions.Catalog.badgesFor("github:someone/thing", ["jdk", "ghidra"])).toEqual([
      "ARM64 Ready",
      "Heavy · Needs JDK/Ghidra",
      "PRoot Node/Python",
    ])
    expect(Extensions.Catalog.badgesFor("github:someone/thing")).toEqual(["ARM64 Ready", "PRoot Node/Python"])
    expect(Extensions.Catalog.badgesFor("builtin:phone")).toEqual(["ARM64 Ready"])
    // A browser is its own weight: Chromium, not a JDK, and the badge says which
    expect(Extensions.Catalog.badgesFor("npm:@playwright/mcp", ["node", "chromium"])).toEqual([
      "ARM64 Ready",
      "Heavy · Needs Chromium/Node",
      "PRoot Node/Python",
    ])
  })

  test("Playwright is heavy for Chromium and GhidraMCP for Java, read off what each one asks for", () => {
    const playwright = Extensions.Catalog.byId("playwright")
    expect(playwright?.kind === "mcp" ? playwright.badges : []).toEqual([
      "ARM64 Ready",
      "Heavy · Needs Chromium/Node",
      "PRoot Node/Python",
    ])
    for (const id of ["ghidra", "ghidra-mcp"]) {
      const entry = Extensions.Catalog.byId(id)
      if (entry?.kind !== "mcp") continue
      expect(entry.badges).toContain("Heavy · Needs JDK/Ghidra")
      expect(entry.badges).not.toContain("Heavy · Needs Chromium/Node")
    }
  })
})
