import { ExtensionCatalog } from "@opencode/core/extensions/catalog"
import { ExtensionRegistry } from "@opencode/core/extensions/registry"
import { ExtensionService } from "@opencode/core/extensions/service"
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

    /**
     * Runs `effect` inside the project's own services.
     *
     * What is installed is a device-wide fact, but an MCP connection belongs to a project: the entry goes into that
     * project's `opencode.json` and its tools appear in that project's chats. Running the install there — rather than in
     * the global scope — is what makes "install it and use it right now" true instead of "restart the app".
     */
    const inProject = <A, E>(directory: string, effect: Effect.Effect<A, E, any>) =>
      Effect.gen(function* () {
        const ref = LocationServiceMap.canonical(Location.Ref.make({ directory: AbsolutePath.make(directory) }))
        const context = yield* locations.contextEffectOption(ref).pipe(Effect.orDie, Effect.scoped)
        if (Option.isNone(context))
          return yield* Effect.fail(
            new InvalidRequestError({
              message: `No project is open at ${directory}. Open it, then install again — an MCP server's tools belong to a project.`,
            }) as E,
          )
        return yield* Effect.provide(context.value)(effect)
      })

    /** The MCP service of a project, when that project is already open. */
    const mcpOf = (directory: string) =>
      Effect.gen(function* () {
        const ref = LocationServiceMap.canonical(Location.Ref.make({ directory: AbsolutePath.make(directory) }))
        const context = yield* locations.contextEffectOption(ref).pipe(Effect.orDie, Effect.scoped)
        return Option.flatMap(context, (services) => Context.getOption(services, McpService.Service))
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
          return yield* extensions.list()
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
          const approved = record?.directory ? inProject(record.directory, extensions.approve(ctx.params.id)) : extensions.approve(ctx.params.id)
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
