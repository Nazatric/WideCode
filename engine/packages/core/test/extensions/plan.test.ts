import { describe, expect, test } from "bun:test"
import { Extensions } from "@opencode/core/extensions/index"

const parse = (value: string) => Extensions.Source.parse(value) as Extensions.Source.Source

describe("Extensions.Plan", () => {
  // The plan is the contract between the browser, the installer and the phone's notification: it has to name absolute
  // binaries, because the engine runs from a background service where PATH is not a login shell's PATH.
  test("an npm server runs through an absolute npx", () => {
    const plan = Extensions.Plan.planMcp(parse("npm:@upstash/context7-mcp"))
    expect(plan.kind).toBe("mcp")
    expect(plan.config).toEqual({ type: "local", command: ["/usr/bin/npx", "-y", "@upstash/context7-mcp"] })
    expect(plan.requirements).toEqual(["node"])
    expect(plan.steps.map((step) => step.id)).toEqual(["node"])
    expect(plan.steps[0]?.verify).toBe("/usr/bin/npx")
  })

  test("a PyPI server runs through uvx, and installing Python is part of the plan", () => {
    const plan = Extensions.Plan.planMcp(parse("pypi:mcp-server-fetch"))
    expect(plan.config).toEqual({ type: "local", command: ["/root/.local/bin/uvx", "mcp-server-fetch"] })
    expect(plan.requirements).toContain("python")
    expect(plan.steps.find((step) => step.id === "python")?.verify).toBe("/root/.local/bin/uvx")
  })

  test("a remote endpoint installs nothing", () => {
    const plan = Extensions.Plan.planMcp(parse("https://mcp.example.com/mcp"))
    expect(plan.config).toEqual({ type: "remote", url: "https://mcp.example.com/mcp" })
    expect(plan.steps).toEqual([])
    expect(plan.notes[0]).toContain("nothing is installed")
  })

  test("the built-in phone server writes no entry, because the app writes the one that works", () => {
    const plan = Extensions.Plan.planMcp(parse("builtin:phone"))
    // The app binds the socket on its own port and locks it with a token it generates; a plan cannot know either, and
    // a wrong entry is worse than none: it replaces a working one with a connection the engine refuses.
    expect(plan.config).toBeUndefined()
    expect(plan.steps).toEqual([])
    expect(plan.notes[0]).toContain("registers it as `phone`")
  })

  test("a repository is cloned and resolves its own entry point, because only the checkout knows it", () => {
    const plan = Extensions.Plan.planMcp(parse("github:LaurieWired/GhidraMCP"), { requirement: ["jdk", "ghidra", "python"] })
    expect(plan.config).toBeUndefined()
    expect(plan.repository).toEqual({
      kind: "repository",
      directory: "/root/.widecode/extensions/ghidra-mcp",
      install: ["/usr/bin/npm", "install", "--omit=dev", "--no-audit", "--no-fund"],
    })
    // Java before Ghidra, and Ghidra implies the JRE it runs on. Python is provisioned for every checkout, because
    // whether it is a Node repository or a Python one is only visible in the files after the clone.
    expect(plan.steps.map((step) => step.id)).toEqual(["git", "node", "python", "jdk", "ghidra"])
    expect(plan.notes.join(" ")).toContain("pyproject.toml")
  })

  test("a repository that needs a variable to start carries it into the entry written after the clone", () => {
    // Ghidra headless finds its installation through GHIDRA_INSTALL_DIR. Without it the server starts and dies on its
    // first line — the kind of failure that looks like a broken extension rather than a missing variable.
    const plan = Extensions.Plan.planMcp(parse("github:samudoria/ghidra-headless-mcp"), {
      requirement: ["git", "python", "jdk", "ghidra"],
      environment: { GHIDRA_INSTALL_DIR: "/opt/ghidra" },
    })
    expect(plan.repository?.environment).toEqual({ GHIDRA_INSTALL_DIR: "/opt/ghidra" })
    expect(plan.steps.map((step) => step.id)).toEqual(["git", "node", "python", "jdk", "ghidra"])
  })

  test("a heavy install says so before it starts", () => {
    const plan = Extensions.Plan.planMcp(parse("github:samudoria/ghidra-headless-mcp"), { requirement: ["jdk", "ghidra"] })
    expect(Extensions.Runtime.isHeavy(plan.steps)).toBe(true)
    expect(Extensions.Runtime.estimateMb(plan.steps)).toBeGreaterThan(400)
    expect(Extensions.Runtime.summary(plan.steps)).toContain("packages")
  })

  test("environment variables land in the MCP entry, and nothing secret is invented", () => {
    const plan = Extensions.Plan.planMcp(parse("npm:@modelcontextprotocol/server-github"), {
      name: "github",
      environment: { GITHUB_PERSONAL_ACCESS_TOKEN: "keystore:github-token" },
    })
    expect(plan.name).toBe("github")
    expect(plan.config).toMatchObject({ environment: { GITHUB_PERSONAL_ACCESS_TOKEN: "keystore:github-token" } })
  })

  test("a skill is copied into one directory, global or project-only", () => {
    const global = Extensions.Plan.planSkill(parse("anthropics/skills@pdf"))
    expect(global.directory).toBe("/root/.config/opencode/skill/pdf")
    expect(global.scope).toBe("global")
    expect(global.steps).toEqual([])
    const project = Extensions.Plan.planSkill(parse("anthropics/skills@pdf"), { scope: "project" })
    expect(project.directory).toBe(".opencode/skill/pdf")
    expect(project.notes.join(" ")).toContain("Only this project")
  })

  test("a skill from an MCP URL is refused instead of installed empty", () => {
    expect(() => Extensions.Plan.planSkill(parse("https://mcp.example.com/mcp"))).toThrow("not from an MCP URL")
  })

  test("a plugin is the npm entry opencode.json lists", () => {
    const plan = Extensions.Plan.planPlugin(parse("npm:opencode-plugin-foo@1.4.0"))
    expect(plan.entry).toBe("opencode-plugin-foo@1.4.0")
    expect(plan.steps.map((step) => step.id)).toEqual(["node"])
    expect(() => Extensions.Plan.planPlugin(parse("github:owner/repo"))).toThrow("npm packages")
  })

  test("every Android permission maps to the manifest name the prompt request uses", () => {
    expect(Extensions.Plan.manifestPermission.all_files).toBe("android.permission.MANAGE_EXTERNAL_STORAGE")
    expect(Extensions.Plan.manifestPermission.location).toBe("android.permission.ACCESS_FINE_LOCATION")
    expect(Extensions.Plan.permissionLabel.notifications).toBe("Notifications")
  })
})
