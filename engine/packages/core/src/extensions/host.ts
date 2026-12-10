export * as ExtensionHost from "./host.js"

import fs from "node:fs/promises"
import path from "node:path"
import { spawn } from "node:child_process"
import { Effect, Layer } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import { Mcp as McpService } from "../mcp/index.js"
import { Mcp } from "@opencode/schema/mcp"
import { ExtensionPersist } from "./persist.js"
import { ExtensionPlan } from "./plan.js"
import type { Source as ExtensionPlanSource } from "./source.js"
import { ExtensionService } from "./service.js"

/**
 * The part of installing that touches the phone.
 *
 * This process *is* the PRoot Ubuntu environment on the device: the engine binary runs inside the rootfs, so `apt-get`
 * and `git` here are the container's. Commands run one at a time, in the order the plan lists them, and the tail of
 * each one's output is what the phone shows as a terminal.
 */
const OUTPUT_TAIL = 4_000

function tail(value: string) {
  return value.length <= OUTPUT_TAIL ? value : value.slice(value.length - OUTPUT_TAIL)
}

export interface Outcome {
  readonly ok: boolean
  readonly output: string
}

/** Runs an argv to completion. A missing binary is an outcome, not a defect: the plan is expected to install it. */
export function run(argv: ReadonlyArray<string>, timeoutMs = 30 * 60_000): Effect.Effect<Outcome> {
  const [file, ...args] = argv
  if (!file) return Effect.succeed({ ok: false, output: "empty command" })
  return Effect.promise(
    () =>
      new Promise<Outcome>((resolve) => {
        let output = ""
        const child = spawn(file, args, { cwd: "/", env: { ...process.env, DEBIAN_FRONTEND: "noninteractive" } })
        const timer = setTimeout(() => {
          output = tail(output + "\n[timed out]")
          child.kill("SIGKILL")
        }, timeoutMs)
        const collect = (chunk: Buffer) => {
          output = tail(output + chunk.toString("utf8"))
        }
        child.stdout?.on("data", collect)
        child.stderr?.on("data", collect)
        child.on("error", (error) => {
          clearTimeout(timer)
          resolve({ ok: false, output: tail(`${output}\n${error.message}`) })
        })
        child.on("close", (code) => {
          clearTimeout(timer)
          resolve({ ok: code === 0, output })
        })
      }),
  )
}

const exists = (file: string) =>
  fs.stat(file).then(
    () => true,
    () => false,
  )

/** `[project.scripts]` from a `pyproject.toml`, lowest-effort parse: the first `name = "module:function"` under it. */
function pyprojectScript(text: string): string | undefined {
  const lines = text.split("\n")
  const at = lines.findIndex((line) => /^\s*\[project\.scripts\]\s*$/.test(line))
  if (at < 0) return undefined
  for (const line of lines.slice(at + 1)) {
    if (/^\s*\[/.test(line)) return undefined
    const match = /^\s*([A-Za-z0-9][A-Za-z0-9._-]*)\s*=/.exec(line)
    if (match?.[1]) return match[1]
  }
  return undefined
}

/**
 * Reads a repository's own entry point so a `github:` install does not have to guess a binary name.
 *
 * Two shapes exist in the wild and the installer used to know only the first: a Node checkout with `bin`/`main`, and a
 * Python one whose `pyproject.toml` names a console script. A Python repository read as Node produced "no bin or main in
 * package.json" — a reason that described the installer, not the repository.
 */
async function repositoryCommand(directory: string): Promise<ReadonlyArray<string>> {
  if (await exists(path.join(directory, "package.json"))) {
    const manifest = JSON.parse(await fs.readFile(path.join(directory, "package.json"), "utf8")) as {
      bin?: string | Record<string, string>
      main?: string
    }
    const bin = typeof manifest.bin === "string" ? manifest.bin : manifest.bin ? Object.values(manifest.bin)[0] : undefined
    const entry = bin ?? manifest.main
    if (!entry) throw new Error("this repository has no bin or main in package.json, so there is nothing to start")
    return ["/usr/bin/node", path.join(directory, entry)]
  }
  const venv = path.join(directory, ".venv", "bin")
  const python = path.join(venv, "python")
  if (await exists(path.join(directory, "pyproject.toml"))) {
    const script = pyprojectScript(await fs.readFile(path.join(directory, "pyproject.toml"), "utf8"))
    if (script && (await exists(path.join(venv, script)))) return [path.join(venv, script)]
  }
  // No console script: a repository whose entry point is a module the README names is still startable by file.
  for (const candidate of ["ghidra_headless_mcp.py", "server.py", "main.py", "mcp_server.py"]) {
    if (await exists(path.join(directory, candidate))) return [python, path.join(directory, candidate)]
  }
  const scripts = await fs.readdir(venv).catch(() => [] as string[])
  const first = scripts.filter((name) => name !== "python" && !name.startsWith("python3") && !name.startsWith("activate")).sort()[0]
  if (first) return [path.join(venv, first)]
  throw new Error("this repository has no package.json bin and no Python console script, so there is nothing to start")
}

/**
 * Writes an MCP entry into the project's config file so it survives a restart.
 *
 * Returns what happened rather than failing: the entry is already live in this process, so a config file that cannot be
 * read is a warning to the person ("until the next restart"), not a failed install.
 */
async function update(apply: (info: Record<string, unknown>) => Record<string, unknown>, done: string): Promise<string> {
  for (const file of ExtensionPersist.CONFIG_FILES) {
    const text = await fs.readFile(file, "utf8").catch(() => undefined)
    if (text === undefined && file !== ExtensionPersist.CONFIG_FILES[0]) continue
    const document = ExtensionPersist.parseDocument(text)
    // Never overwrite a file this cannot understand: losing someone's providers to a stray comment is not a trade.
    if (document.type === "unreadable")
      return `opencode.jsonc could not be read (${document.reason}), so this entry lasts until the engine restarts`
    const next = apply(document.info)
    // A config file that cannot be written is a sentence, not a failed install: the entry is already live in this
    // process, and on a phone the directory can genuinely be missing or read-only (HOME pointing nowhere is exactly
    // how this reached a real device: the whole approval died with a 500 and nothing said why).
    try {
      await fs.mkdir(path.dirname(file), { recursive: true })
      await fs.writeFile(file, `${JSON.stringify(next, null, 2)}\n`, "utf8")
    } catch (error) {
      const reason = error instanceof Error ? (error as NodeJS.ErrnoException).code ?? error.message : String(error)
      return `${path.basename(file)} could not be written (${reason}), so this lasts until the engine restarts`
    }
    return done
  }
  return "kept for this session only"
}

async function persist(name: string, config: Mcp.ServerConfig, remove = false): Promise<string> {
  return update(
    (info) => (remove ? ExtensionPersist.withoutEntry(info, name) : ExtensionPersist.withEntry(info, name, config)),
    remove ? "removed from opencode.jsonc" : "written to opencode.jsonc",
  )
}

/**
 * Records a switch-off (or back on) in the config file.
 *
 * Called after the live connect/disconnect, and failure is not fatal: the live state already changed, and the sentence
 * says whether the file agreed.
 */
export async function setEnabled(name: string, enabled: boolean): Promise<string> {
  return update(
    (info) => ExtensionPersist.withEnabled(info, name, enabled),
    enabled ? "switched on in opencode.jsonc" : "switched off in opencode.jsonc",
  )
}

export const makeHandler = Effect.fn("Extensions.makeHandler")(function* () {
  const install: ExtensionService.HandlerShape<any>["install"] = (plan: ExtensionPlan.InstallPlan & { readonly source: ExtensionPlanSource }, progress) =>
    Effect.gen(function* () {
      for (const step of plan.steps) {
        yield* progress(step.label)
        const outcome = yield* run([...step.command])
        if (!outcome.ok) {
          yield* progress(step.label, outcome.output)
          return yield* Effect.fail(new Error(`${step.label} failed: ${outcome.output.split("\n").filter(Boolean).pop() ?? "unknown error"}`))
        }
        yield* progress(step.label, "done")
      }

      if (plan.kind === "mcp") {
        // Resolved when an install runs: the extension surface is global, and an MCP connection belongs to a Location.
        const mcp: McpService.Interface = yield* McpService.Service
        const config = plan.config
        if (config) {
          yield* progress("Writing the MCP entry")
          yield* mcp.add(plan.name, config)
          // Runtime state only: the file is what makes it survive the phone rebooting.
          const saved = yield* Effect.promise(() => persist(plan.name, config))
          yield* progress("Saving it to opencode.jsonc", saved)
          return
        }
        const repository = plan.repository
        if (!repository && plan.config === undefined) {
          // Nothing to run and nothing to write: the app owns this one (the phone's bridge). Approving it is the
          // person saying "yes", not the engine installing anything.
          yield* progress("Using the app's own bridge")
          return
        }
        if (!repository) return yield* Effect.fail(new Error("this plan has neither an entry nor a checkout"))
        yield* progress("Cloning the repository")
        yield* Effect.promise(() => fs.rm(repository.directory, { recursive: true, force: true }))
        yield* Effect.promise(() => fs.mkdir(path.dirname(repository.directory), { recursive: true }))
        const source = plan.source
        const url =
          source?.kind === "github" && source.owner && source.repo
            ? `https://github.com/${source.owner}/${source.repo}.git`
            : undefined
        if (!url) return yield* Effect.fail(new Error("only GitHub repositories can be cloned"))
        const clone = yield* run(["/usr/bin/git", "clone", "--depth", "1", ...(source?.kind === "github" && source.ref ? ["--branch", source.ref] : []), url, repository.directory])
        if (!clone.ok) return yield* Effect.fail(new Error(`git clone failed: ${clone.output.split("\n").filter(Boolean).pop()}`))
        yield* progress("Installing the repository's packages")
        // What to install is the checkout's own answer, not the plan's assumption: a Node repository gets npm, a Python
        // one gets a virtual environment with its requirements. Both are installed into the checkout, so removing the
        // extension removes them too.
        const layout = yield* Effect.promise(async () => ({
          node: await exists(path.join(repository.directory, "package.json")),
          python:
            (await exists(path.join(repository.directory, "pyproject.toml"))) ||
            (await exists(path.join(repository.directory, "requirements.txt"))) ||
            (await exists(path.join(repository.directory, "setup.py"))),
          requirements: await exists(path.join(repository.directory, "requirements.txt")),
        }))
        if (layout.python && !layout.node) {
          const venv = path.join(repository.directory, ".venv")
          const made = yield* run(["/root/.local/bin/uv", "venv", "--python", "3.12", venv])
          if (!made.ok) return yield* Effect.fail(new Error(`uv venv failed: ${made.output.split("\n").filter(Boolean).pop()}`))
          const target = layout.requirements ? ["-r", path.join(repository.directory, "requirements.txt")] : ["-e", repository.directory]
          const installed = yield* run(["/root/.local/bin/uv", "pip", "install", "--python", path.join(venv, "python"), ...target])
          if (!installed.ok) return yield* Effect.fail(new Error(`pip install failed: ${installed.output.split("\n").filter(Boolean).pop()}`))
        } else {
          const install = yield* run([...repository.install])
          if (!install.ok) return yield* Effect.fail(new Error(`npm install failed: ${install.output.split("\n").filter(Boolean).pop()}`))
        }
        const command = yield* Effect.tryPromise({ try: () => repositoryCommand(repository.directory), catch: (error) => new Error(String(error)) })
        yield* progress("Writing the MCP entry")
        const entry: Mcp.ServerConfig = {
          type: "local",
          command: [...command],
          ...(repository.environment ? { environment: { ...repository.environment } } : {}),
        }
        yield* mcp.add(plan.name, entry)
        const saved = yield* Effect.promise(() => persist(plan.name, entry))
        yield* progress("Saving it to opencode.jsonc", saved)
        return
      }

      if (plan.kind === "skill") {
        const directory = plan.directory
        const source = plan.source
        if (directory === undefined) return yield* Effect.fail(new Error("this skill plan has no directory"))
        if (source?.kind !== "github" || !source.owner || !source.repo) return yield* Effect.fail(new Error("a skill has to come from a GitHub repository"))
        const temporary = path.join("/tmp", `widecode-skill-${Date.now()}`)
        yield* progress("Fetching the skill")
        const clone = yield* run(["/usr/bin/git", "clone", "--depth", "1", ...(source.ref ? ["--branch", source.ref] : []), `https://github.com/${source.owner}/${source.repo}.git`, temporary])
        if (!clone.ok) return yield* Effect.fail(new Error(`git clone failed: ${clone.output.split("\n").filter(Boolean).pop()}`))
        const from = path.join(temporary, source.path ?? ".")
        const target = directory.startsWith("/") ? directory : path.join("/", directory)
        yield* Effect.tryPromise({
          try: async () => {
            const entries = await fs.readdir(from)
            const manifest = entries.find((entry) => entry.toUpperCase() === "SKILL.MD")
            if (!manifest) throw new Error("this repository has no SKILL.md in that directory")
            await fs.rm(target, { recursive: true, force: true })
            await fs.mkdir(path.dirname(target), { recursive: true })
            await fs.cp(from, target, { recursive: true })
          },
          catch: (error) => new Error(String(error instanceof Error ? error.message : error)),
        })
        yield* progress("Copying SKILL.md")
        yield* run(["/usr/bin/env", "rm", "-rf", temporary])
        return
      }

      return yield* Effect.fail(new Error("plugins are installed from their package name in settings, not from a checkout"))
    })

  const remove: ExtensionService.HandlerShape<any>["remove"] = (kind, name, directory) =>
    Effect.gen(function* () {
      if (kind === "mcp") {
        const mcp: McpService.Interface = yield* McpService.Service
        yield* mcp.remove(name).pipe(Effect.catch(() => Effect.void))
        // The file keeps the entry alive across restarts, so uninstalling has to take it out of the file too.
        yield* Effect.promise(() => persist(name, { type: "local", command: [] }, true)).pipe(Effect.ignore)
        return
      }
      const target = kind === "skill" ? `${ExtensionPlan.HOME.skills}/${name}` : `${ExtensionPlan.HOME.extensions}/${name}`
      yield* run(["/usr/bin/env", "rm", "-rf", target]).pipe(Effect.asVoid)
    })

  return { install, remove } satisfies ExtensionService.HandlerShape<any>
})

/** The service with the on-device handler attached. */
export const node = makeGlobalNode({
  service: ExtensionService.Service,
  layer: Layer.effect(
    ExtensionService.Service,
    Effect.gen(function* () {
      const handler = yield* makeHandler()
      // The list survives a restart the way MCP entries do: the skill's files were always on disk, but the record of
      // them was not, so the phone showed an empty Discover after every engine restart.
      return yield* ExtensionService.make({ handler, records: ExtensionPersist.RECORDS_FILE })
    }),
  ),
  deps: [],
})
