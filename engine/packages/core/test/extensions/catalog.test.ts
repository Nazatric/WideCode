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
    expect(names).toEqual(expect.arrayContaining(["rea", "ghidra", "ghidra-mcp", "r2mcp", "context7", "github", "filesystem", "fetch", "sqlite", "playwright", "sequential-thinking"]))
    const skills = Extensions.Catalog.SKILLS.map((entry) => entry.source)
    expect(skills).toEqual(expect.arrayContaining(["github:aicodeking/leanrea", "github:vercel-labs/agent-skills", "github:anthropics/skills", "github:coderabbitai/skills"]))
  })

  test("search narrows by words, kind and category", () => {
    expect(Extensions.Catalog.search({ query: "ghidra" }).length).toBeGreaterThanOrEqual(2)
    expect(Extensions.Catalog.search({ query: "ghidra", kind: "mcp" }).map((entry) => entry.id)).toEqual(
      expect.arrayContaining(["ghidra", "ghidra-mcp"]),
    )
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
    expect(Extensions.Catalog.badgesFor("github:someone/thing", ["jdk", "ghidra"])).toEqual(["Heavy · Needs JDK/Ghidra", "PRoot Node/Python"])
    expect(Extensions.Catalog.badgesFor("github:someone/thing")).toEqual(["PRoot Node/Python"])
    expect(Extensions.Catalog.badgesFor("builtin:phone")).toEqual(["ARM64 Ready"])
  })
})
