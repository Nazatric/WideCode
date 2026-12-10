export * as ExtensionService from "./service.js"

import { Clock, Context, Effect, Layer, Ref, Schema } from "effect"
import { mkdirSync, readFileSync, writeFileSync } from "node:fs"
import { dirname } from "node:path"
import { ExtensionCatalog } from "./catalog.js"
import { ExtensionPersist } from "./persist.js"
import { planMcp, planPlugin, planSkill, type AndroidPermission, type InstallPlan, type SkillScope } from "./plan.js"
import * as Runtime from "./runtime.js"
import { isFailure, parse, suggestedName, type Source } from "./source.js"

/**
 * Installing extensions, with a person in the loop.
 *
 * An agent can ask for an MCP, a skill or a plugin mid-conversation, and a person can tap Install in the browser. Both
 * end up here, and both wait for an approval before anything runs: an install is code execution on the phone, which is
 * exactly the thing a prompt injection wants. The service owns that state machine; the work itself (running apt inside
 * Ubuntu, writing `opencode.json`, copying `SKILL.md`) is injected, so every transition is testable off-device.
 */
export type Kind = InstallPlan["kind"]

export const State = Schema.Literals(["pending", "installing", "installed", "failed", "denied"])
export type State = typeof State.Type

export interface Extension {
  readonly id: string
  readonly kind: Kind
  readonly name: string
  /** The source as it was typed, so a retry installs what the person meant. */
  readonly source: string
  /** The catalog name when the source is one WideCode ships, otherwise the install name. */
  readonly catalog: string
  readonly state: State
  readonly permissions: ReadonlyArray<AndroidPermission>
  readonly downloadMb: number
  readonly heavy: boolean
  readonly message: string
  /**
   * The provisioning steps this install will run, as labels ("apt-get install nodejs"), and which one is running now.
   *
   * The first use of a language runtime is a long silent minute on a slow phone; the labels are what the card counts
   * down, and `step` is how far it got.
   */
  readonly steps: ReadonlyArray<string>
  readonly step: number
  readonly updatedAt: number
  /** The project an MCP entry belongs to; MCP connections are per-Location, skills and plugins are not. */
  readonly directory: string
}

export class InvalidSource extends Schema.TaggedError<InvalidSource>()("Extensions.InvalidSource", {
  message: Schema.String,
}) {}

export class NotFound extends Schema.TaggedError<NotFound>()("Extensions.NotFound", {
  id: Schema.String,
}) {}

export class Unavailable extends Schema.TaggedError<Unavailable>()("Extensions.Unavailable", {
  message: Schema.String,
}) {}

/** What the caller wants installed. `kind` is inferred when it is missing. */
export interface Request {
  readonly source: string
  readonly kind?: Kind
  readonly name?: string
  readonly scope?: SkillScope
  readonly environment?: Readonly<Record<string, string>>
  readonly permissions?: ReadonlyArray<AndroidPermission>
  readonly reason?: string
  readonly directory?: string
}

/** The work an approved install does. A fake in tests; `Mcp.Service` plus PRoot on the phone. */
export interface HandlerShape<R = any> {
  readonly install: (
    plan: InstallPlan & { readonly source: Source },
    progress: (label: string, output?: string) => Effect.Effect<void>,
  ) => Effect.Effect<void, Error, R>
  readonly remove: (kind: Kind, name: string, directory?: string) => Effect.Effect<void, Error, R>
}

export class Handler extends Context.Service<Handler, HandlerShape<any>>()("@opencode/Extensions/Handler") {}

export interface Interface {
  readonly list: () => Effect.Effect<ReadonlyArray<Extension>>
  readonly pending: () => Effect.Effect<ReadonlyArray<Extension>>
  /** Plans the request and parks it as `pending`; nothing runs until `approve`. */
  readonly request: (input: Request) => Effect.Effect<Extension, InvalidSource>
  /** Runs an approved install. A failed dependency leaves the record `failed` with the reason. */
  readonly approve: (id: string) => Effect.Effect<Extension, NotFound | Unavailable | Error, any>
  readonly deny: (id: string) => Effect.Effect<Extension, NotFound>
  readonly remove: (id: string) => Effect.Effect<void, NotFound | Unavailable | Error, any>
  /** Registers an MCP that is already in `opencode.json`, so the list shows catalog entries it did not install. */
  readonly adopt: (name: string, source: string, directory?: string) => Effect.Effect<void>
  /** The plan an install would run, for the confirm sheet. */
  readonly preview: (input: Request) => Effect.Effect<InstallPlan & { readonly source: Source }, InvalidSource>
}

export interface Options {
  /** The R is the handler's own: the on-device one needs the MCP service, a test's needs nothing. */
  readonly handler?: HandlerShape<any>
  /**
   * Where to keep the list between runs.
   *
   * Without it the records live and die with the process: that is what made an installed skill disappear from the phone
   * after the engine restarted, even though the skill's folder was still on disk. Absent in tests and in any host that
   * has nowhere to write, which keeps the in-memory behaviour honest rather than pretending.
   */
  readonly records?: string
}

/** A URL or a package is an MCP; a repository with a skill name is that skill. */
export function infer(source: Source): Kind {
  if (source.kind === "github") return source.skill !== undefined ? "skill" : "mcp"
  if (source.kind === "builtin") return "mcp"
  return "mcp"
}

export function preview(input: Request): InstallPlan & { readonly source: Source } {
  const parsed = parse(input.source)
  if (isFailure(parsed)) throw new InvalidSource({ message: parsed.reason })
  const source: Source = parsed
  const kind = input.kind ?? infer(source)
  const name = input.name ?? suggestedName(source)
  switch (kind) {
    case "mcp": {
      // A catalog entry knows things the source string does not: the runtime its server needs and the environment it
      // will not start without. Both go into the plan, so an entry from the browser installs the same way a hand-typed
      // one does — and an entry that needs Python gets Python.
      const catalog = ExtensionCatalog.match(input.source)
      const requirements = catalog?.kind === "mcp" ? catalog.requirements.slice() : []
      const environment = { ...(catalog?.kind === "mcp" ? catalog.environment : undefined), ...input.environment }
      return {
        ...planMcp(source, {
          name,
          ...(Object.keys(environment).length > 0 ? { environment } : {}),
          permissions: input.permissions,
          requirement: requirements,
        }),
        source,
      }
    }
    case "skill":
      return { ...planSkill(source, { name, scope: input.scope }), source }
    case "plugin":
      return { ...planPlugin(source, { name }), source }
  }
}

/** The file's text, or null when it is missing or unreadable: both mean "nothing was installed yet". */
function readText(path: string): string | null {
  try {
    return readFileSync(path, "utf8")
  } catch {
    return null
  }
}

export const make = Effect.fn("Extensions.make")(function* (options: Options = {}) {
  const handler = options.handler
  const file = options.records
  // What a previous run wrote, so a restart does not look like "nothing was ever installed".
  const text = file === undefined ? null : readText(file)
  const seed = text === null ? [] : (ExtensionPersist.parseRecords(text) ?? [])
  const records = yield* Ref.make<ReadonlyMap<string, Extension>>(
    new Map((seed as unknown as ReadonlyArray<Extension>).map((record) => [record.id, record])),
  )

  /**
   * The servers the app itself runs are listed from the first start, not offered as something to add.
   *
   * `builtin:phone` is the app's own bridge: it needs no install, no download and no approval, so a catalog card that
   * said "Add → Waiting for your Allow → Installed" was a queue with nothing in it. A record that is already there —
   * including one someone denied — is left alone.
   */
  yield* Ref.updateAndGet(records, (current) => {
    const next = new Map(current)
    for (const entry of ExtensionCatalog.MCP) {
      if (!entry.source.startsWith("builtin:")) continue
      const id = `mcp:${entry.source.slice("builtin:".length)}`
      if (next.has(id)) continue
      next.set(id, {
        id,
        kind: "mcp",
        name: entry.id,
        source: entry.source,
        catalog: entry.name,
        state: "installed",
        permissions: entry.permissions,
        downloadMb: 0,
        heavy: false,
        message: "Built into WideCode",
        steps: [],
        step: 0,
        updatedAt: 0,
        directory: "",
      })
    }
    return next
  })

  /** Rewrites the list beside the config. Failure is not fatal: the session still has the records in memory. */
  const save = Effect.gen(function* () {
    if (file === undefined) return
    const list = Array.from((yield* Ref.get(records)).values())
    yield* Effect.sync(() => {
      try {
        mkdirSync(dirname(file), { recursive: true })
        writeFileSync(file, JSON.stringify(list, null, 2))
      } catch {
        // A phone that cannot write its config directory keeps the list for this session only.
      }
    })
  })

  const put = (record: Extension) =>
    Ref.update(records, (current) => {
      const next = new Map(current)
      next.set(record.id, record)
      return next
    }).pipe(Effect.andThen(save))

  const list = () => Ref.get(records).pipe(Effect.map((map) => Array.from(map.values())))

  const request = Effect.fn("Extensions.request")(function* (input: Request) {
    const built = yield* Effect.try({
      try: () => preview(input),
      catch: (error) => (error instanceof InvalidSource ? error : new InvalidSource({ message: String(error) })),
    })
    // Nothing to run and nothing to write: the app owns this server (the phone bridge), it is listed as installed, and
    // asking for it again is not a request that needs approving.
    const nothingToDo = built.kind === "mcp" && built.steps.length === 0 && built.config === undefined && built.repository === undefined
    const existing = nothingToDo ? (yield* Ref.get(records)).get(`${built.kind}:${built.name}`) : undefined
    if (existing !== undefined && existing.state === "installed") return existing
    const now = yield* Clock.currentTimeMillis
    const record: Extension = {
      id: `${built.kind}:${built.name}`,
      kind: built.kind,
      name: built.name,
      source: input.source.trim(),
      catalog: ExtensionCatalog.match(input.source)?.name ?? built.name,
      state: "pending",
      permissions: built.permissions,
      downloadMb: Runtime.estimateMb(built.steps),
      heavy: Runtime.isHeavy(built.steps),
      message: input.reason ?? built.notes[0] ?? "Waiting for your OK",
      steps: built.steps.map((step) => step.label),
      step: 0,
      updatedAt: now,
      directory: input.directory ?? "",
    }
    yield* put(record)
    return record
  })

  const settle = (id: string, state: State, message: string, step?: number) =>
    Effect.gen(function* () {
      const map = yield* Ref.get(records)
      const found = map.get(id)
      if (!found) return yield* new NotFound({ id })
      const now = yield* Clock.currentTimeMillis
      const next: Extension = { ...found, state, message, updatedAt: now, ...(step === undefined ? {} : { step }) }
      yield* put(next)
      return next
    })

  const require = (id: string) =>
    Ref.get(records).pipe(
      Effect.flatMap((map) => {
        const found = map.get(id)
        return found ? Effect.succeed(found) : Effect.fail(new NotFound({ id }))
      }),
    )

  const approve = Effect.fn("Extensions.approve")(function* (id: string) {
    const found = yield* require(id)
    if (handler === undefined) return yield* new Unavailable({ message: "no installer is available in this process" })
    const built = yield* Effect.try({
      try: () => preview({ source: found.source, kind: found.kind, name: found.name }),
      catch: (error) => (error instanceof InvalidSource ? error : new InvalidSource({ message: String(error) })),
    })
    yield* settle(id, "installing", "Installing")
    // Each line the installer reports is one of the plan's steps, so the card can show "3 of 5" while it runs.
    const labels = built.steps.map((step) => step.label)
    const progress = (label: string, output?: string) => {
      const at = labels.indexOf(label)
      return settle(id, "installing", output ? `${label}: ${output}` : label, at < 0 ? undefined : at + 1).pipe(
        Effect.ignore,
      )
    }
    const result = yield* handler.install({ ...built, directory: found.directory }, progress).pipe(
      Effect.as(true),
      Effect.catch((error) => settle(id, "failed", error.message).pipe(Effect.as(false))),
    )
    if (!result) {
      const map = yield* Ref.get(records)
      return map.get(id)!
    }
    return yield* settle(id, "installed", built.kind === "mcp" ? "Connected" : "Installed")
  })

  const deny = (id: string) => settle(id, "denied", "Not installed")

  const remove = Effect.fn("Extensions.remove")(function* (id: string) {
    const found = yield* require(id)
    if (handler === undefined) return yield* new Unavailable({ message: "no installer is available in this process" })
    yield* handler.remove(found.kind, found.name, found.directory)
    yield* Ref.update(records, (current) => {
      const next = new Map(current)
      next.delete(id)
      return next
    }).pipe(Effect.andThen(save))
  })

  /**
   * Records a server that is already configured — by hand in `opencode.json`, or by an earlier WideCode — as installed.
   *
   * Adoption is how a project that predates this screen still shows up in it: an MCP someone wrote themselves should
   * not be the one server the browser pretends not to know about.
   */
  const adopt = Effect.fn("Extensions.adopt")(function* (name: string, source: string, directory = "") {
    const now = yield* Clock.currentTimeMillis
    yield* put({
      id: `mcp:${name}`,
      kind: "mcp",
      name,
      source,
      catalog: ExtensionCatalog.match(source)?.name ?? name,
      state: "installed",
      permissions: [],
      downloadMb: 0,
      heavy: false,
      message: "Configured in this project",
      steps: [],
      step: 0,
      updatedAt: now,
      directory,
    })
  })

  return {
    list,
    pending: () => list().pipe(Effect.map((items) => items.filter((item) => item.state === "pending"))),
    request,
    approve,
    deny,
    remove,
    adopt,
    preview: (input: Request) =>
      Effect.try({
        try: () => preview(input),
        catch: (error) => (error instanceof InvalidSource ? error : new InvalidSource({ message: String(error) })),
      }),
  }
})

export class Service extends Context.Service<Service, Interface>()("@opencode/Extensions/Service") {}

export const layer = (options: Options = {}) => Layer.effect(Service, make(options))

/** The payload consumed by `ExtensionEvent.ApprovalRequested`, as the server publishes it. */
export interface ApprovalEvent {
  readonly id: string
  readonly kind: Kind
  readonly name: string
  readonly source: string
  readonly reason: string
  readonly permissions: ReadonlyArray<string>
  readonly downloadMb: number
  readonly heavy: boolean
}

/** The event the phone turns into an Allow/Deny card and a high-priority notification. */
export function approvalEvent(id: string, record: Extension, reason: string): ApprovalEvent {
  return {
    id,
    kind: record.kind,
    name: record.name,
    source: record.source,
    reason,
    permissions: [...record.permissions],
    downloadMb: record.downloadMb,
    heavy: record.heavy,
  }
}
