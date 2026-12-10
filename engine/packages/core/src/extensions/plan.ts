export * as ExtensionPlan from "./plan.js"

import { Mcp } from "@opencode/schema/mcp"
import { BIN, provision, type Requirement, type Step } from "./runtime.js"
import { suggestedName, type Source } from "./source.js"

/**
 * Turning a source into work.
 *
 * An install plan is everything WideCode needs to know before it touches the phone: the `opencode.json` entry (for an
 * MCP), the packages to install inside PRoot, the Android permissions to ask for, and the notes to show the user while
 * a heavy install runs. Nothing here executes anything, so every decision is testable without a device.
 */
export type Kind = "mcp" | "skill" | "plugin"

/** Android permissions an extension can ask for, named the way a person would say them. */
export type AndroidPermission = "all_files" | "camera" | "location" | "microphone" | "notifications" | "contacts"

export const manifestPermission: Record<AndroidPermission, string> = {
  all_files: "android.permission.MANAGE_EXTERNAL_STORAGE",
  camera: "android.permission.CAMERA",
  location: "android.permission.ACCESS_FINE_LOCATION",
  microphone: "android.permission.RECORD_AUDIO",
  notifications: "android.permission.POST_NOTIFICATIONS",
  contacts: "android.permission.READ_CONTACTS",
}

export const permissionLabel: Record<AndroidPermission, string> = {
  all_files: "All files access",
  camera: "Camera",
  location: "Location",
  microphone: "Microphone",
  notifications: "Notifications",
  contacts: "Contacts",
}

/**
 * A GitHub source is run from its checkout, and only the checkout knows its entry point: the installer reads
 * `package.json`'s `bin` (or a `pyproject.toml` script) after the clone and finishes the command from that. Plans say
 * so instead of inventing a binary name.
 */
export interface RepositoryCommand {
  readonly kind: "repository"
  readonly directory: string
  readonly install: ReadonlyArray<string>
  /** Environment the server needs in `opencode.json`; it cannot be known before the checkout's own manifest is read. */
  readonly environment?: Readonly<Record<string, string>>
}

export interface InstallPlan {
  readonly kind: Kind
  readonly key: string
  readonly name: string
  /** MCP only: what goes into `opencode.json`. Missing when the command needs the checkout first. */
  readonly config?: Mcp.ServerConfig
  /** MCP only: the checkout that has to resolve its own entry point. */
  readonly repository?: RepositoryCommand
  /** Skill only: where the files go, and who sees them. */
  readonly directory?: string
  readonly scope?: SkillScope
  /** Plugin only: the entry `opencode.json` lists. */
  readonly entry?: string
  readonly requirements: ReadonlyArray<Requirement>
  readonly steps: ReadonlyArray<Step>
  readonly permissions: ReadonlyArray<AndroidPermission>
  readonly notes: ReadonlyArray<string>
}

/** Where installed things live inside the PRoot rootfs. */
export const HOME = {
  extensions: "/root/.widecode/extensions",
  skills: "/root/.config/opencode/skill",
} as const

export interface McpOptions {
  readonly name?: string
  readonly environment?: Readonly<Record<string, string>>
  readonly requirement?: ReadonlyArray<Requirement>
  readonly permissions?: ReadonlyArray<AndroidPermission>
  readonly disabled?: boolean
}

const npx = (name: string, version?: string): ReadonlyArray<string> => [BIN.npx, "-y", version ? `${name}@${version}` : name]
const uvx = (name: string, version?: string): ReadonlyArray<string> => [BIN.uvx, version ? `${name}==${version}` : name]

/** The MCP entry for a server WideCode can run without knowing anything about the checkout. */
export function planMcp(source: Source, options: McpOptions = {}): InstallPlan {
  const name = options.name ?? suggestedName(source)
  const base = {
    kind: "mcp" as const,
    key: name,
    name,
    permissions: options.permissions ?? [],
  }

  if (source.kind === "remote") {
    const config: Mcp.ServerConfig = {
      type: "remote",
      url: source.url,
      ...(options.disabled ? { disabled: true } : {}),
      ...(options.environment ? { headers: options.environment } : {}),
    }
    return {
      ...base,
      config,
      requirements: [],
      steps: [],
      notes: ["Connects over the network: nothing is installed on the phone."],
    }
  }

  if (source.kind === "builtin") {
    // The phone's own bridge is shipped inside the app, which runs it on a loopback socket locked by a random token and
    // writes that entry itself. So there is nothing here to install and nothing to write: a URL invented here could
    // only be wrong — a fixed port, no token — and installing it replaced a working entry with one the engine then
    // refuses to connect to.
    return {
      ...base,
      requirements: [],
      steps: [],
      notes: [
        "Built into WideCode: the app runs the bridge and registers it as `phone`. Switch it on under Connectors to use it.",
      ],
    }
  }

  const requirements: Requirement[] = []
  const notes: string[] = []
  let config: Mcp.ServerConfig | undefined
  let repository: RepositoryCommand | undefined

  if (source.kind === "npm") {
    requirements.push("node")
    config = {
      type: "local",
      command: [...npx(source.name, source.version)],
      ...(options.environment ? { environment: { ...options.environment } } : {}),
      ...(options.disabled ? { disabled: true } : {}),
    }
    notes.push(`Runs ${source.name} through npx, first use downloads it inside Ubuntu.`)
  } else if (source.kind === "pypi") {
    requirements.push("python")
    config = {
      type: "local",
      command: [...uvx(source.name, source.version)],
      ...(options.environment ? { environment: { ...options.environment } } : {}),
      ...(options.disabled ? { disabled: true } : {}),
    }
    notes.push(`Runs ${source.name} through uvx, in an isolated Python environment.`)
  } else {
    const directory = `${HOME.extensions}/${name}`
    // A checkout is one of two things in practice: a Node server with a `bin`, or a Python one with a console script.
    // `npm install` on a Python repository fails with a sentence about a missing package.json, and the install used to
    // stop there — the reason GhidraMCP read "Installed" and then never connected. The installer decides from what the
    // checkout actually contains; the plan just has to make sure both runtimes can be there.
    requirements.push("git", "node", "python")
    repository = {
      kind: "repository",
      directory,
      install: [BIN.npm, "install", "--omit=dev", "--no-audit", "--no-fund"],
      ...(options.environment ? { environment: options.environment } : {}),
    }
    notes.push(`Clones the repository into ${directory} and reads its own entry point from package.json or pyproject.toml.`)
    notes.push("A repository that only ships a remote MCP URL does not need this: add the URL instead.")
  }

  for (const requirement of options.requirement ?? []) if (!requirements.includes(requirement)) requirements.push(requirement)
  return { ...base, requirements, steps: provision(requirements), ...(config ? { config } : {}), ...(repository ? { repository } : {}), notes }
}

/** Port the Android app serves its built-in phone MCP on. */
/** Kept for the app's own default port: the engine never dials it, the app binds it. */
export const BUILTIN_PHONE_PORT = 4097

export type SkillScope = "global" | "project"

export interface SkillOptions {
  readonly name?: string
  readonly scope?: SkillScope
}

export interface SkillPlan extends Omit<InstallPlan, "kind" | "config"> {
  readonly kind: "skill"
  readonly scope: SkillScope
  readonly directory: string
}

/** A skill is files: `SKILL.md` and whatever sits beside it, copied into one skill directory. */
export function planSkill(source: Source, options: SkillOptions = {}): SkillPlan {
  const name = options.name ?? suggestedName(source)
  const scope = options.scope ?? "global"
  if (source.kind === "remote") {
    // A remote URL is an MCP endpoint, not a skill: copy the files by hand instead of failing silently
    throw new Error("a skill comes from a repository, an npm package or a PyPI package, not from an MCP URL")
  }
  if (source.kind === "pypi") throw new Error("skills are Markdown: install from a repository or an npm package")
  const directory = scope === "project" ? `.opencode/skill/${name}` : `${HOME.skills}/${name}`
  return {
    kind: "skill",
    scope,
    directory,
    key: name,
    name,
    requirements: [],
    steps: [],
    permissions: [],
    notes: [
      `Copies SKILL.md${source.kind === "github" && source.path ? ` from ${source.path}` : ""} into ${directory}.`,
      scope === "project" ? "Only this project sees the skill." : "Every project on this phone sees the skill.",
    ],
  }
}

export interface PluginPlan extends Omit<InstallPlan, "kind" | "config"> {
  readonly kind: "plugin"
  /** The entry that goes into `opencode.json`'s `plugin` array. */
  readonly entry: string
}

/** An OpenCode plugin is an npm package name (or a file inside the project) listed in `opencode.json`. */
export function planPlugin(source: Source, options: { readonly name?: string } = {}): PluginPlan {
  const name = options.name ?? suggestedName(source)
  if (source.kind === "remote") throw new Error("a plugin is a package or a local file, not a URL")
  if (source.kind !== "npm") throw new Error("plugins are npm packages: use the package name the repository publishes")
  const entry = source.version ? `${source.name}@${source.version}` : source.name
  return {
    kind: "plugin",
    entry,
    key: name,
    name,
    requirements: ["node"],
    steps: provision(["node"]),
    permissions: [],
    notes: [`Adds "${entry}" to the plugin list and installs it inside Ubuntu.`],
  }
}
