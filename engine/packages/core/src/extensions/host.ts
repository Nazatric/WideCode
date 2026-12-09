export * as ExtensionHost from "./host.js"

import fs from "node:fs/promises"
import path from "node:path"
import { spawn } from "node:child_process"
import { Effect, Layer } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import { Mcp as McpService } from "../mcp/index.js"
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

/** Reads a repository's own entry point so a `github:` install does not have to guess a binary name. */
async function repositoryCommand(directory: string): Promise<ReadonlyArray<string>> {
  const manifest = JSON.parse(await fs.readFile(path.join(directory, "package.json"), "utf8")) as {
    bin?: string | Record<string, string>
    main?: string
  }
  const bin = typeof manifest.bin === "string" ? manifest.bin : manifest.bin ? Object.values(manifest.bin)[0] : undefined
  const entry = bin ?? manifest.main
  if (!entry) throw new Error("this repository has no bin or main in package.json, so there is nothing to start")
  return ["/usr/bin/node", path.join(directory, entry)]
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
        if (plan.config) {
          yield* progress("Writing the MCP entry")
          yield* mcp.add(plan.name, plan.config)
          return
        }
        const repository = plan.repository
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
        const install = yield* run([...repository.install])
        if (!install.ok) return yield* Effect.fail(new Error(`npm install failed: ${install.output.split("\n").filter(Boolean).pop()}`))
        const command = yield* Effect.tryPromise({ try: () => repositoryCommand(repository.directory), catch: (error) => new Error(String(error)) })
        yield* progress("Writing the MCP entry")
        yield* mcp.add(plan.name, { type: "local", command: [...command] })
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
      return yield* ExtensionService.make({ handler })
    }),
  ),
  deps: [],
})
