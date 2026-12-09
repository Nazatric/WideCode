import { describe, expect, test } from "bun:test"
import { Extensions } from "@opencode/core/extensions/index"

describe("Extensions.Source.parse", () => {
  // A person types what they have: a repo, a package name, a link. Everything downstream reads one shape.
  test("reads the short forms a person actually types", () => {
    expect(Extensions.Source.parse("morluto/rea")).toMatchObject({ kind: "github", owner: "morluto", repo: "rea" })
    expect(Extensions.Source.parse("  @upstash/context7-mcp  ")).toMatchObject({ kind: "npm", name: "@upstash/context7-mcp" })
    expect(Extensions.Source.parse("mcp-server-fetch")).toMatchObject({ kind: "npm", name: "mcp-server-fetch" })
    expect(Extensions.Source.parse("npm:rea-agents@1.2.0")).toMatchObject({ kind: "npm", name: "rea-agents", version: "1.2.0" })
    expect(Extensions.Source.parse("pypi:mcp-server-sqlite")).toMatchObject({ kind: "pypi", name: "mcp-server-sqlite" })
    expect(Extensions.Source.parse("uvx:mcp-server-fetch")).toMatchObject({ kind: "pypi", name: "mcp-server-fetch" })
  })

  test("keeps a scoped npm name's own @scope when a version follows", () => {
    expect(Extensions.Source.parse("@modelcontextprotocol/server-github@2.1.0")).toEqual({
      kind: "npm",
      name: "@modelcontextprotocol/server-github",
      version: "2.1.0",
    })
  })

  test("reads GitHub links, including a branch and a subtree, as the same repository", () => {
    expect(Extensions.Source.parse("https://github.com/LaurieWired/GhidraMCP")).toMatchObject({
      kind: "github",
      owner: "LaurieWired",
      repo: "GhidraMCP",
    })
    expect(Extensions.Source.parse("https://github.com/aicodeking/leanrea.git")).toMatchObject({ repo: "leanrea" })
    expect(Extensions.Source.parse("https://github.com/anthropics/skills/tree/main/frontend-design")).toMatchObject({
      owner: "anthropics",
      repo: "skills",
      ref: "main",
      path: "frontend-design",
    })
    // a link to the file installs the directory that holds it
    expect(Extensions.Source.parse("https://github.com/anthropics/skills/blob/main/pdf/SKILL.md")).toMatchObject({
      ref: "main",
      path: "pdf",
    })
  })

  test("reads owner/repo@skill as a skill of that repository", () => {
    expect(Extensions.Source.parse("anthropics/skills@pdf")).toMatchObject({
      kind: "github",
      owner: "anthropics",
      repo: "skills",
      skill: "pdf",
    })
  })

  test("reads a remote MCP endpoint, and remembers whether it speaks SSE", () => {
    expect(Extensions.Source.parse("https://mcp.example.com/mcp")).toEqual({
      kind: "remote",
      url: "https://mcp.example.com/mcp",
      transport: "http",
    })
    expect(Extensions.Source.parse("https://mcp.example.com/sse")).toMatchObject({ transport: "sse" })
  })

  test("says why a string cannot be installed instead of guessing", () => {
    const empty = Extensions.Source.parse("   ")
    expect(Extensions.Source.isFailure(empty) && empty.reason).toContain("paste a GitHub repository")
    const deep = Extensions.Source.parse("owner/repo/extra")
    expect(Extensions.Source.isFailure(deep) && deep.reason).toContain("owner/repo")
    const git = Extensions.Source.parse("https://gitlab.com/owner/repo.git")
    expect(Extensions.Source.isFailure(git) && git.reason).toContain("only GitHub")
    const scheme = Extensions.Source.parse("ftp://example.com/x")
    expect(Extensions.Source.isFailure(scheme) && scheme.reason).toContain("http and https")
    expect(Extensions.Source.parse("not a source!")).toMatchObject({ kind: "invalid" })
  })

  test("names an install after its source, without a version or a scope", () => {
    expect(Extensions.Source.suggestedName(Extensions.Source.parse("morluto/rea") as Extensions.Source.Source)).toBe("rea")
    expect(Extensions.Source.suggestedName(Extensions.Source.parse("@upstash/context7-mcp") as Extensions.Source.Source)).toBe("context7-mcp")
    expect(
      Extensions.Source.suggestedName(Extensions.Source.parse("https://mcp.example.com/api/mcp") as Extensions.Source.Source),
    ).toBe("mcp-example-com-mcp")
  })

  test("keys the same source the same way, so an install can be recognised as an update", () => {
    const a = Extensions.Source.parse("npm:@upstash/context7-mcp@1.0.0") as Extensions.Source.Source
    const b = Extensions.Source.parse("@upstash/context7-mcp") as Extensions.Source.Source
    expect(Extensions.Source.key(a)).toBe(Extensions.Source.key(b))
    expect(Extensions.Source.key(Extensions.Source.parse("anthropics/skills@pdf") as Extensions.Source.Source)).toBe(
      "github:anthropics/skills#pdf",
    )
  })
})
