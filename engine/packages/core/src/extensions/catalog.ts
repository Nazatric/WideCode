export * as ExtensionCatalog from "./catalog.js"

import type { Requirement } from "./runtime.js"
import type { AndroidPermission } from "./plan.js"

/**
 * The starter catalog.
 *
 * WideCode ships this list so the browser is useful with no network at all: it is the set of servers and skills that
 * are known to work on an arm64 phone inside PRoot Ubuntu. Everything here is a *source string* — the same thing a
 * person can paste — so a catalog entry and a custom install go through exactly one code path.
 */
export type Badge =
  | "ARM64 Ready"
  | "PRoot Node/Python"
  | "Heavy · Needs JDK/Ghidra"
  | "Heavy · Needs Chromium/Node"
  | "Remote HTTP"
  | "x86-Only Warning"

export interface McpEntry {
  readonly id: string
  readonly kind: "mcp"
  readonly name: string
  readonly description: string
  readonly category: "reverse-engineering" | "code" | "web" | "data" | "phone" | "productivity"
  readonly source: string
  readonly requirements: ReadonlyArray<Requirement>
  readonly permissions: ReadonlyArray<AndroidPermission>
  readonly badges: ReadonlyArray<Badge>
  readonly homepage?: string
  /**
   * Environment the server needs to start (a Ghidra install directory, a data folder).
   *
   * Without it a catalog entry could only be installed by hand-editing `opencode.json` afterwards, which is how a
   * "working" catalog row ended in a server that failed on its first line for want of one variable.
   */
  readonly environment?: Readonly<Record<string, string>>
}

/**
 * A plugin is an npm package the engine loads into itself.
 *
 * The Plugins tab was empty because this list did not exist: the search it runs could only ever answer with MCPs and
 * skills, so a whole kind of extension had nothing behind it. These are real packages, all pure JavaScript with no
 * native binaries, so they install and run inside PRoot on an arm64 phone.
 */
export interface PluginEntry {
  readonly id: string
  readonly kind: "plugin"
  readonly name: string
  readonly description: string
  readonly category: "context" | "memory" | "ui" | "workflow"
  readonly source: string
  readonly badges: ReadonlyArray<Badge>
  readonly homepage?: string
}

export interface SkillEntry {
  readonly id: string
  readonly kind: "skill"
  readonly name: string
  readonly description: string
  readonly category: "reverse-engineering" | "design" | "code-review" | "documents" | "phone" | "web"
  readonly source: string
  readonly badges: ReadonlyArray<Badge>
  readonly homepage?: string
}

export type Entry = McpEntry | SkillEntry | PluginEntry

/**
 * A badge says what an entry costs before someone taps Add, so it is read from the source and the requirements and
 * never typed by hand: the hand-typed kind is how Playwright shipped wearing "Needs JDK/Ghidra" while it needed
 * Chromium, and how every npm entry could claim "ARM64 Ready" while a desktop-only one said the same.
 */
const mcp = (entry: Omit<McpEntry, "kind" | "badges">): McpEntry => ({
  ...entry,
  kind: "mcp",
  badges: badgesFor(entry.source, entry.requirements),
})
const plugin = (entry: Omit<PluginEntry, "kind" | "badges">): PluginEntry => ({
  ...entry,
  kind: "plugin",
  badges: badgesFor(entry.source),
})
const skill = (entry: Omit<SkillEntry, "kind" | "badges">): SkillEntry => ({
  ...entry,
  kind: "skill",
  badges: badgesFor(entry.source, []),
})

export const MCP: ReadonlyArray<McpEntry> = [
  mcp({
    id: "phone",
    name: "Phone",
    description:
      "The phone itself: notifications, clipboard, camera, location, the Downloads folder and sharing. Built into WideCode, no install.",
    category: "phone",
    source: "builtin:phone",
    requirements: [],
    permissions: ["notifications", "camera", "location", "all_files"],
  }),
  mcp({
    id: "rea",
    name: "REA · Reverse Engineer Anything",
    description: "Decompiles APKs, inspects native libraries and drives a device from one agent, on the phone itself.",
    category: "reverse-engineering",
    source: "npm:rea-agents",
    requirements: ["jadx", "apktool", "binwalk", "radare2"],
    permissions: [],
    homepage: "https://github.com/morluto/rea",
  }),
  mcp({
    id: "ghidra",
    name: "Ghidra headless",
    // The old entry cloned LaurieWired/GhidraMCP: a Ghidra *extension* plus a client that talks to a running Ghidra with
    // its plugin loaded. On a phone that is a server that can never start — no X display, no plugin install — which is
    // exactly how it failed after "Installed". This one runs Ghidra in-process through PyGhidra: no GUI, no plugin, no
    // bridge, just the analyzer.
    description:
      "Ghidra's headless analyzer as tools: import and auto-analyse a binary, then decompile it, disassemble it, follow references and annotate it. Runs Ghidra in-process — no GUI, no plugin.",
    category: "reverse-engineering",
    source: "github:samudoria/ghidra-headless-mcp",
    requirements: ["git", "python", "jdk", "ghidra"],
    permissions: [],
    environment: { GHIDRA_INSTALL_DIR: "/opt/ghidra" },
    homepage: "https://github.com/samudoria/ghidra-headless-mcp",
  }),
  mcp({
    id: "r2mcp",
    name: "radare2 MCP",
    description: "radare2's analysis, disassembly and patch workflow as tools, on binaries you open in the workspace.",
    category: "reverse-engineering",
    source: "npm:r2mcp",
    requirements: ["radare2", "node"],
    permissions: [],
  }),
  mcp({
    id: "context7",
    name: "Context7",
    description: "Up-to-date documentation for the libraries in the project, so the agent stops guessing at APIs.",
    category: "code",
    source: "npm:@upstash/context7-mcp",
    requirements: ["node"],
    permissions: [],
    homepage: "https://github.com/upstash/context7",
  }),
  mcp({
    id: "github",
    name: "GitHub",
    description: "Issues, pull requests, code search and reviews through the official GitHub server.",
    category: "code",
    source: "npm:@modelcontextprotocol/server-github",
    requirements: ["node"],
    permissions: [],
    homepage: "https://github.com/modelcontextprotocol/servers",
  }),
  mcp({
    id: "filesystem",
    name: "Filesystem",
    description: "Read and write files under the directories you allow. Inside WideCode that means the project folder.",
    category: "code",
    source: "npm:@modelcontextprotocol/server-filesystem",
    requirements: ["node"],
    permissions: [],
    homepage: "https://github.com/modelcontextprotocol/servers",
  }),
  mcp({
    id: "fetch",
    name: "Fetch",
    description: "Fetches a URL and turns it into Markdown the model can read, without a browser.",
    category: "web",
    source: "pypi:mcp-server-fetch",
    requirements: ["python"],
    permissions: [],
    homepage: "https://github.com/modelcontextprotocol/servers",
  }),
  mcp({
    id: "sqlite",
    name: "SQLite",
    description: "Query and write SQLite databases: read an app's storage, build a report, edit a corpus.",
    category: "data",
    source: "pypi:mcp-server-sqlite",
    requirements: ["python", "sqlite"],
    permissions: [],
    homepage: "https://github.com/modelcontextprotocol/servers",
  }),
  mcp({
    id: "playwright",
    name: "Playwright",
    description: "Drives a Chromium the agent controls: click through a page, take a screenshot, check a flow.",
    category: "web",
    source: "npm:@playwright/mcp",
    requirements: ["node", "chromium"],
    permissions: [],
    homepage: "https://github.com/microsoft/playwright-mcp",
  }),
  mcp({
    id: "sequential-thinking",
    name: "Sequential Thinking",
    description: "Structured, revisable thought steps for long problems, kept out of the answer itself.",
    category: "productivity",
    source: "npm:@modelcontextprotocol/server-sequential-thinking",
    requirements: ["node"],
    permissions: [],
    homepage: "https://github.com/modelcontextprotocol/servers",
  }),
]

export const SKILLS: ReadonlyArray<SkillEntry> = [
  skill({
    id: "leanrea",
    name: "Lean REA",
    description: "An 8 KB MIT skill that replaces a heavy reverse-engineering agent with fastest-path CLI workflows: jadx, apktool, binwalk, sqlite3, radare2, Ghidra.",
    category: "reverse-engineering",
    source: "github:aicodeking/leanrea",
    homepage: "https://github.com/aicodeking/leanrea",
  }),
  skill({
    id: "vercel-agent-skills",
    name: "Agent Skills",
    description: "Web, React, UI and performance skills from Vercel: how to build a page that stays fast.",
    category: "web",
    source: "github:vercel-labs/agent-skills",
    homepage: "https://github.com/vercel-labs/agent-skills",
  }),
  skill({
    id: "anthropic-skills",
    name: "Anthropic Skills",
    description: "Frontend design, documents and multi-step workflows from Anthropic's public skill set.",
    category: "design",
    source: "github:anthropics/skills",
    homepage: "https://github.com/anthropics/skills",
  }),
  skill({
    id: "awesome-claude-skills",
    name: "Awesome Skills",
    description: "The community collection: small skills for everything from changelogs to slide decks.",
    category: "documents",
    source: "github:ComposioHQ/awesome-claude-skills",
    homepage: "https://github.com/ComposioHQ/awesome-claude-skills",
  }),
  skill({
    id: "coderabbit-skills",
    name: "Code Review Skills",
    description: "Review, autofix and security skills, laid out for OpenCode's skills index.",
    category: "code-review",
    source: "github:coderabbitai/skills",
    homepage: "https://github.com/coderabbitai/skills",
  }),
  skill({
    id: "widecode-phone",
    name: "Use the phone",
    description: "How to reach the phone through WideCode's Phone MCP: notifications, clipboard, camera, location, Downloads, share.",
    category: "phone",
    source: "builtin:phone",
  }),
  skill({
    id: "widecode-workspace",
    name: "Stay in the project",
    description: "The workspace rules: where files live, when reading outside is allowed, how to copy something in safely.",
    category: "phone",
    source: "builtin:workspace",
  }),
  skill({
    id: "widecode-arm64-tools",
    name: "ARM64 tooling",
    description: "What is installed inside Ubuntu on the phone and how to use it: uv/uvx, npx, jadx, apktool, radare2, Ghidra headless.",
    category: "reverse-engineering",
    source: "builtin:arm64-tools",
  }),
]

export const PLUGINS: ReadonlyArray<PluginEntry> = [
  plugin({
    id: "dcp",
    name: "Dynamic Context Pruning",
    description:
      "Drops tool output the conversation has already moved past, so a long session on a phone-sized context stays inside the window instead of being compacted into guesses.",
    category: "context",
    source: "npm:@tarquinen/opencode-dcp",
    homepage: "https://github.com/Tarquinen/opencode-dynamic-context-pruning",
  }),
  plugin({
    id: "magic-context",
    name: "Magic Context",
    description: "Carries what a past session learned into the next one: cross-session memory and context management.",
    category: "memory",
    source: "npm:@cortexkit/opencode-magic-context",
    homepage: "https://github.com/cortexkit/magic-context",
  }),
  plugin({
    id: "subagent-statusline",
    name: "Subagent Statusline",
    description: "Puts the state of a running subagent on the status line, so a background job is visible instead of guessed at.",
    category: "ui",
    source: "npm:opencode-subagent-statusline",
    homepage: "https://github.com/Joaquinvesapa/sub-agent-statusline",
  }),
  plugin({
    id: "unicorn",
    name: "Unicorn",
    description:
      "A collection of small plugins with their own switches: retries, a notepad, image handling, prompt search, notifications.",
    category: "workflow",
    source: "npm:@max10240/opencode-plugin-unicorn",
    homepage: "https://github.com/Max10240/opencode-plugin-unicorn",
  }),
]

export const ALL: ReadonlyArray<Entry> = [...MCP, ...SKILLS, ...PLUGINS]

export function byId(id: string): Entry | undefined {
  return ALL.find((entry) => entry.id === id)
}

export interface Filter {
  readonly kind?: "mcp" | "skill" | "plugin"
  readonly category?: Entry["category"]
  readonly query?: string
}

/** Keyword search over name, description and category, plus the two filters the UI shows as chips. */
export function search(filter: Filter = {}): ReadonlyArray<Entry> {
  const query = filter.query?.trim().toLowerCase() ?? ""
  return ALL.filter((entry) => {
    if (filter.kind && entry.kind !== filter.kind) return false
    if (filter.category && entry.category !== filter.category) return false
    if (query.length === 0) return true
    const haystack = `${entry.name} ${entry.description} ${entry.category} ${entry.source}`.toLowerCase()
    return query.split(/\s+/).every((word) => haystack.includes(word))
  })
}

/** Which catalog entry a source belongs to, so an installed MCP shows its badge and description. */
export function match(source: string): Entry | undefined {
  const normal = source.trim().toLowerCase()
  return ALL.find((entry) => entry.source.toLowerCase() === normal)
}

/**
 * Badges for a source WideCode has never seen before — a custom install or a registry hit.
 * They answer one question: will this work on this phone, and what will it cost.
 */
export function badgesFor(source: string, requirements: ReadonlyArray<Requirement> = []): ReadonlyArray<Badge> {
  const normal = source.trim().toLowerCase()
  // A remote server does not run here at all, so what it needs locally is beside the point.
  if (normal.startsWith("http://") || normal.startsWith("https://")) return ["Remote HTTP"]
  // Nothing in the catalog is x86-only yet; the badge exists for a source that turns out to be.
  const found: Array<Badge> = ["ARM64 Ready"]
  if (requirements.includes("chromium")) found.push("Heavy · Needs Chromium/Node")
  if (requirements.includes("ghidra") || requirements.includes("jdk")) found.push("Heavy · Needs JDK/Ghidra")
  if (normal.startsWith("npm:") || normal.startsWith("pypi:") || normal.startsWith("github:")) {
    found.push("PRoot Node/Python")
  }
  return found
}
