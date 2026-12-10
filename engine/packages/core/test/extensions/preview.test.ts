import { describe, expect, test } from "bun:test"
import { Effect } from "effect"
import { ExtensionPreview } from "@opencode/core/extensions/preview"
import { ExtensionService } from "@opencode/core/extensions/service"

const run = (source: string, fetch?: (url: string) => Promise<{ ok: boolean; status: number; text: string }>) =>
  Effect.runPromise(ExtensionPreview.read(source, fetch === undefined ? {} : { fetch }))

describe("ExtensionPreview.urlFor", () => {
  test("a bare repository reads SKILL.md at the root", () => {
    expect(ExtensionPreview.urlFor({ kind: "github", owner: "anthropics", repo: "skills" })).toBe(
      "https://raw.githubusercontent.com/anthropics/skills/HEAD/SKILL.md",
    )
  })

  test("owner/repo@skill and a tree link both mean a folder", () => {
    expect(ExtensionPreview.urlFor({ kind: "github", owner: "a", repo: "b", skill: "review" })).toBe(
      "https://raw.githubusercontent.com/a/b/HEAD/review/SKILL.md",
    )
    expect(ExtensionPreview.urlFor({ kind: "github", owner: "a", repo: "b", ref: "main", path: "skills/pdf" })).toBe(
      "https://raw.githubusercontent.com/a/b/main/skills/pdf/SKILL.md",
    )
  })

  test("an npm package has no SKILL.md to preview", () => {
    const result = ExtensionPreview.urlFor({ kind: "npm", name: "@scope/pkg" })
    expect(typeof result === "string" ? result : result.reason).toContain("GitHub")
  })
})

describe("ExtensionPreview.read", () => {
  test("returns the text and the URL it came from", async () => {
    const result = await run("anthropics/skills", async (url) => ({ ok: true, status: 200, text: `from ${url}` }))
    expect(result).toMatchObject({ truncated: false })
    if ("markdown" in result) expect(result.markdown).toContain("raw.githubusercontent.com")
  })

  test("a 404 is a sentence about the file, not an exception", async () => {
    const result = await run("owner/repo", async () => ({ ok: false, status: 404, text: "" }))
    expect("reason" in result && result.reason).toContain("no SKILL.md")
  })

  test("a network failure is a sentence too", async () => {
    const result = await run("owner/repo", async () => {
      throw new Error("Network is unreachable")
    })
    expect("reason" in result && result.reason).toContain("unreachable")
  })

  test("a long file is cut at the cap and says so", async () => {
    const result = await run("owner/repo", async () => ({ ok: true, status: 200, text: "x".repeat(ExtensionPreview.MAX_BYTES + 10) }))
    if ("markdown" in result) {
      expect(result.truncated).toBe(true)
      expect(result.markdown.length).toBe(ExtensionPreview.MAX_BYTES)
    }
  })

  test("a source that is not a repository is refused before any request", async () => {
    let called = false
    const result = await run("not a source @@", async () => {
      called = true
      return { ok: true, status: 200, text: "" }
    })
    expect("reason" in result).toBe(true)
    expect(called).toBe(false)
  })
})

describe("ExtensionPreview.summarize", () => {
  test("reads the header a person cares about", () => {
    const summary = ExtensionPreview.summarize('---\nname: pdf\ndescription: "Read a PDF"\n---\n\nSteps here.')
    expect(summary.name).toBe("pdf")
    expect(summary.description).toBe("Read a PDF")
    expect(summary.body).toContain("Steps here.")
  })

  test("a file with no header is all body", () => {
    const summary = ExtensionPreview.summarize("Just instructions.")
    expect(summary.name).toBeUndefined()
    expect(summary.body).toBe("Just instructions.")
  })
})

describe("Extensions.Service.preview — a catalog entry brings what the source string cannot say", () => {
  test("the Ghidra entry installs Python, JDK and Ghidra, and remembers GHIDRA_INSTALL_DIR for the entry", () => {
    const plan = ExtensionService.preview({ source: "github:samudoria/ghidra-headless-mcp" })
    // Read the plans the browser runs, not a hand-built one: "Add" on the Discover screen goes through exactly this.
    expect(plan.steps.map((step) => step.id)).toEqual(["git", "node", "python", "jdk", "ghidra"])
    expect(plan.repository?.environment).toEqual({ GHIDRA_INSTALL_DIR: "/opt/ghidra" })
  })

  test("an unknown repository gets the same treatment a pasted source gets", () => {
    const plan = ExtensionService.preview({ source: "github:someone/some-server" })
    expect(plan.steps.map((step) => step.id)).toEqual(["git", "node", "python"])
    expect(plan.repository?.environment).toBeUndefined()
  })
})
