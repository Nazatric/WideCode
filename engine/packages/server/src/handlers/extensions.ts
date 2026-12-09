import { ExtensionCatalog } from "@opencode/core/extensions/catalog"
import { ExtensionRegistry } from "@opencode/core/extensions/registry"
import { ExtensionService } from "@opencode/core/extensions/service"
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
    const registry = new ExtensionRegistry.Client((url, init) =>
      Effect.runPromise(Effect.promise(() => fetch(url, init as RequestInit))).then((response) => ({
        ok: response.ok,
        status: response.status,
        json: () => response.json(),
      })),
    )

    return handlers
      .handle("extensions.list", () => extensions.list())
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
          return yield* extensions
            .approve(ctx.params.id)
            .pipe(Effect.mapError((error) => new InvalidRequestError({ message: describe(error) })))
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
          yield* extensions
            .remove(ctx.params.id)
            .pipe(Effect.mapError((error) => new InvalidRequestError({ message: describe(error) })))
          return HttpApiSchema.NoContent.make()
        }),
      )
  }),
)
