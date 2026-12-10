import { ExtensionCatalog } from "@opencode/core/extensions/catalog"
import { ExtensionHost } from "@opencode/core/extensions/host"
import { ExtensionPreview } from "@opencode/core/extensions/preview"
import { ExtensionRegistry } from "@opencode/core/extensions/registry"
import { ExtensionService } from "@opencode/core/extensions/service"
import type { Instance } from "@opencode/core/instance"
import { LocationServiceMap } from "@opencode/core/location-service-map"
import { Location } from "@opencode/core/location"
import { AbsolutePath } from "@opencode/schema/schema"
import { Context, Option } from "effect"
import { Mcp as McpService } from "@opencode/core/mcp/index"
import { ExtensionSource } from "@opencode/core/extensions/source"
import { Effect } from "effect"
import { InvalidRequestError } from "@opencode/protocol/errors"
import { HttpApiBuilder, HttpApiSchema } from "effect/http-api"
import { Api } from "../api"

/** A message the app can show, whatever shape the failure came in. */
const describe = (error: unknown) =>
  error instanceof Error
    ? error.message
    : typeof error === "object" && error !== null && "message" in error
      ? String((error as { message: unknown }).message)
      : String(error)

/**
 * `/api/extensions/*`.
 *
 * The phone talks to this instead of talking to the Official MCP Registry itself: the registry's page shape and the
 * "can this run on arm64" judgement live in one place, and a phone that is offline still has the shipped catalog.
 */
export const ExtensionsHandler = HttpApiBuilder.group(Api, "server.extensions", (handlers) =>
  Effect.gen(function* () {
    const extensions = yield* ExtensionService.Service
    const locations = yield* LocationServiceMap.Service

    /** The config key the app's own bridge uses for the phone connector ("phone" for the "Phone" record). */
    const builtinPhoneName = (record: { readonly source?: string | undefined }) => {
      const parts = (record.source ?? "").toLowerCase().split(/[:/]/)
      return parts[parts.length - 1] ?? ""
    }

    /**
     * Runs `effect` inside the project's own services.
     *
     * What is installed is a device-wide fact, but an MCP connection belongs to a project: the entry goes into that
     * project's `opencode.json` and its tools appear in that project's chats. Running the install there — rather than in
     * the global scope — is what makes "install it and use it right now" true instead of "restart the app".
     */
    const inProject = <A, E>(directory: string, effect: Effect.Effect<A, E, any>) =>
      Effect.gen(function* () {
        const at = directory.trim()
        const context = yield* servicesAt(at === "" ? process.cwd() : at)
        if (Option.isNone(context))
          return yield* Effect.fail(
            new InvalidRequestError({
              message: `There is no directory at ${directory}. Open a project, then try again — an MCP server's tools belong to a project.`,
            }) as E,
          )
        return yield* Effect.provide(context.value)(effect)
      })

    /**
     * The services of a project, opening it when it is not open yet.
     *
     * What is installed is a device-wide fact, but an MCP connection belongs to a project: the entry goes into that
     * project's `opencode.json` and its tools appear in that chats there. An empty directory means the engine's own,
     * and a project that is merely not open is opened rather than refused — the app asks without a directory whenever
     * no chat exists yet, and "No project is open at ." was a sentence about an empty string that nobody could act on.
     */
    const servicesAt = (directory: string) =>
      Effect.gen(function* () {
        const ref = LocationServiceMap.canonical(Location.Ref.make({ directory: AbsolutePath.make(directory) }))
        const cached = yield* locations.contextEffectOption(ref).pipe(Effect.scoped)
        if (Option.isSome(cached)) return cached
        const opened: Option.Option<Context.Context<Instance.Services>> = yield* Effect.scoped(
          locations.contextEffect(ref),
        ).pipe(
          Effect.map((context) => Option.some<Context.Context<Instance.Services>>(context)),
          Effect.catchCause(() => Effect.succeed(Option.none<Context.Context<Instance.Services>>())),
        )
        return opened
      })

    /** The MCP service of a project, when that project is already open. */
    const mcpOf = (directory: string) =>
      Effect.gen(function* () {
        const ref = LocationServiceMap.canonical(Location.Ref.make({ directory: AbsolutePath.make(directory) }))
        const context = yield* locations.contextEffectOption(ref).pipe(Effect.orDie, Effect.scoped)
        return Option.flatMap(context, (services) => Context.getOption(services, McpService.Service))
      })
    /**
     * Names the engine reports a live connection for, with the reason when there is one.
     *
     * This is what makes the browser honest about "installed": an entry can be in the list and still be refused by the
     * engine (a missing binary, a server that wants a sign-in), and a screen that shows a green tick over a broken
     * connection is worse than one that shows nothing.
     */
    const connections = (directory: string) =>
      Effect.gen(function* () {
        const mcp = yield* mcpOf(directory)
        if (Option.isNone(mcp)) return new Map<string, { status: string; error?: string }>()
        const servers = yield* mcp.value.servers()
        return new Map(
          servers.map((server) => [
            server.name as string,
            {
              status: server.status.status as string,
              ...(server.status.status === "failed" || server.status.status === "needs_auth"
                ? { error: server.status.error }
                : {}),
            },
          ]),
        )
      }).pipe(Effect.catch(() => Effect.succeed(new Map<string, { status: string; error?: string }>())))

    const withStatus = (items: ReadonlyArray<ExtensionService.Extension>, live: Map<string, { status: string; error?: string }>) =>
      items.map((item) => {
        if (item.kind !== "mcp") return item
        const connection = live.get(item.name)
        if (connection === undefined) return item
        return { ...item, status: connection.status, ...(connection.error === undefined ? {} : { error: connection.error }) }
      })

    const registry = new ExtensionRegistry.Client((url, init) =>
      Effect.runPromise(Effect.promise(() => fetch(url, init as RequestInit))).then((response) => ({
        ok: response.ok,
        status: response.status,
        json: () => response.json(),
      })),
    )

    return handlers
      .handle(
        "extensions.list",
        Effect.fnUntraced(function* (ctx) {
          const directory = ctx.query.directory
          if (directory) {
            // A project's opencode.json can list MCP servers WideCode did not install. They are installed by any honest
            // reading of the word, so the list adopts them: a server someone configured by hand should not be the one
            // the Discover screen pretends not to know about. Adoption is a convenience, so a project that is not open
            // is not a reason for the list to fail.
            yield* Effect.gen(function* () {
              const mcp = yield* mcpOf(directory)
              if (Option.isNone(mcp)) return
              const known = new Set(
                (yield* extensions.list()).filter((item) => item.kind === "mcp").map((item) => item.name),
              )
              for (const server of yield* mcp.value.servers())
                if (!known.has(server.name)) yield* extensions.adopt(server.name, server.title ?? server.name, directory)
            }).pipe(Effect.catch(() => Effect.void))
          }
          const live = directory ? yield* connections(directory) : new Map<string, { status: string; error?: string }>()
          return withStatus(yield* extensions.list(), live)
        }),
      )
      .handle("extensions.catalog", (ctx) => {
        const kind = ctx.query.kind
        const category = ctx.query.category as ExtensionCatalog.Entry["category"] | undefined
        return Effect.succeed(
          ExtensionCatalog.search({
            ...(kind ? { kind } : {}),
            ...(category ? { category } : {}),
            ...(ctx.query.q ? { query: ctx.query.q } : {}),
          }),
        )
      })
      .handle(
        "extensions.registry",
        Effect.fnUntraced(function* (ctx) {
          const page = yield* Effect.tryPromise({
            try: () => registry.search({ ...(ctx.query.q ? { query: ctx.query.q } : {}), ...(ctx.query.cursor ? { cursor: ctx.query.cursor } : {}) }),
            catch: (error) => error,
          }).pipe(
            // an unreachable registry is an empty page with a cursor that is not advanced, not a broken screen
            Effect.catch(() => Effect.succeed({ servers: [], count: 0 } as ExtensionRegistry.Page)),
          )
          return {
            servers: page.servers.map((server) => {
              const source = ExtensionRegistry.sourceOf(server)
              const unsupported = ExtensionRegistry.unsupported(server)
              return {
                // The registry knows what a server needs; the badges say whether this phone can give it. An entry that
                // cannot run here says so in the same place the catalog's own warning sits.
                badges: unsupported
                  ? ["x86-Only Warning"]
                  : ExtensionCatalog.badgesFor(
                      source ? ExtensionSource.key(source) : "",
                      ExtensionRegistry.requirementsOf(server),
                    ),
                name: server.name,
                ...(server.title ? { title: server.title } : {}),
                description: server.description,
                version: server.version,
                ...(server.repository ? { repository: server.repository } : {}),
                ...(source ? { source: ExtensionSource.key(source) } : {}),
                ...(unsupported ? { unsupported } : {}),
              }
            }),
            ...(page.next ? { next: page.next } : {}),
          }
        }),
      )
      .handle(
        "extensions.skill",
        Effect.fnUntraced(function* (ctx) {
          const result = yield* ExtensionPreview.read(ctx.query.source)
          if ("reason" in result)
            return yield* new InvalidRequestError({ message: result.reason })
          return { markdown: result.markdown, url: result.url, truncated: result.truncated }
        }),
      )
      .handle(
        "extensions.request",
        Effect.fnUntraced(function* (ctx) {
          return yield* extensions.request(ctx.payload).pipe(
            Effect.mapError((error) => new InvalidRequestError({ message: error.message })),
          )
        }),
      )
      .handle(
        "extensions.approve",
        Effect.fnUntraced(function* (ctx) {
          const record = (yield* extensions.list()).find((item) => item.id === ctx.params.id)
          const approved = inProject(record?.directory ?? "", extensions.approve(ctx.params.id))
          return yield* approved.pipe(Effect.mapError((error) => new InvalidRequestError({ message: describe(error) })))
        }),
      )
      .handle(
        "extensions.deny",
        Effect.fnUntraced(function* (ctx) {
          return yield* extensions
            .deny(ctx.params.id)
            .pipe(Effect.mapError((error) => new InvalidRequestError({ message: describe(error) })))
        }),
      )
      .handle(
        "extensions.toggle",
        Effect.fnUntraced(function* (ctx) {
          const record = (yield* extensions.list()).find((item) => item.id === ctx.params.id)
          if (record === undefined) return yield* new InvalidRequestError({ message: `No extension with id ${ctx.params.id}` })
          if (record.kind !== "mcp")
            return yield* new InvalidRequestError({
              message: "Only an MCP server can be switched on and off; a skill is used when the agent loads it.",
            })
          const result = yield* inProject(
            record.directory,
            Effect.gen(function* () {
              const mcp = yield* McpService.Service
              // The record's name is the catalog's ("Phone"), the config key is the server's ("phone"). Asking to
              // connect the wrong one threw a "no such server" that was swallowed, so the switch reported nothing and
              // looked like it had snapped back on its own.
              const known = yield* mcp.servers()
              const name =
                known.find((item) => item.name === record.name) ??
                known.find((item) => item.name.toLowerCase() === record.name.toLowerCase()) ??
                known.find((item) => item.name.toLowerCase() === builtinPhoneName(record))
              const server = name
              if (server === undefined)
                return {
                  status: ctx.payload.enabled ? "failed" : "disabled",
                  ...(ctx.payload.enabled
                    ? {
                        error: `No MCP server named ${record.name} is configured in this project, so there is nothing to connect. Open WideCode, turn the connector on there — its own bridge registers the entry — then try again.`,
                      }
                    : {}),
                }
              yield* ctx.payload.enabled
                ? mcp.connect(server.name).pipe(Effect.catch(() => Effect.void))
                : mcp.disconnect(server.name).pipe(Effect.catch(() => Effect.void))
              // The live switch is not the whole answer: without the file, a restart turns the server back on.
              yield* Effect.promise(() => ExtensionHost.setEnabled(server.name, ctx.payload.enabled))
              // The live view after the switch: the engine's own verdict, not a guess. A server that vanished from
              // the config between the two reads keeps the honest answer rather than an empty status.
              const after = (yield* mcp.servers()).find((item) => item.name === server.name)
              return after?.status ?? { status: ctx.payload.enabled ? "failed" : "disabled" }
            }),
          ).pipe(Effect.mapError((error) => new InvalidRequestError({ message: describe(error) })))
          return {
            ...record,
            ...(result === undefined ? {} : { status: result.status as string }),
            ...(result !== undefined && (result.status === "failed" || result.status === "needs_auth")
              ? { error: result.error }
              : {}),
          }
        }),
      )
      .handle(
        "extensions.remove",
        Effect.fnUntraced(function* (ctx) {
          const record = (yield* extensions.list()).find((item) => item.id === ctx.params.id)
          const removed = record?.directory ? inProject(record.directory, extensions.remove(ctx.params.id)) : extensions.remove(ctx.params.id)
          yield* removed.pipe(Effect.mapError((error) => new InvalidRequestError({ message: describe(error) })))
          return HttpApiSchema.NoContent.make()
        }),
      )
  }),
)
