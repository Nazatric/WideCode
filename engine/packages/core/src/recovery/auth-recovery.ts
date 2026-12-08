export * as RecoveryAuth from "./auth-recovery.js"

import { Context, Deferred, Effect, Exit, Layer, Ref } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"

/**
 * Single-flight credential refresh.
 *
 * A parallel agent fan-out routinely lands five subagents on the same expired OAuth token at once. Each of them sees a
 * `401`, and each would call the identity provider. Providers count those calls, and some revoke a token family when
 * several refreshes race. This registry collapses all callers that arrive while a refresh is in flight onto one
 * execution and hands every caller the same outcome.
 */
export interface Outcome<A, E> {
  readonly exit: Exit.Exit<A, E>
  /** How many callers shared this execution; `1` means there was nothing to deduplicate. */
  readonly sharedWith: number
}

export interface Interface {
  /**
   * Runs `effect` for `key`, or joins the run already in flight for that key. The effect runs exactly once per
   * overlapping window, and every caller sees its exit.
   */
  readonly run: <A, E, R>(key: string, effect: Effect.Effect<A, E, R>) => Effect.Effect<Outcome<A, E>, never, R>
  /** Number of refreshes that actually ran, per key. Exposed so tests can assert "exactly once". */
  readonly executions: Effect.Effect<ReadonlyMap<string, number>>
  readonly inFlight: Effect.Effect<number>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/RecoveryAuth") {}

interface Entry {
  readonly deferred: Deferred.Deferred<Exit.Exit<unknown, unknown>>
  callers: number
}

export const layer = Layer.effect(
  Service,
  Effect.gen(function* () {
    const flights = yield* Ref.make(new Map<string, Entry>())
    const counts = yield* Ref.make(new Map<string, number>())

    const run = <A, E, R>(key: string, effect: Effect.Effect<A, E, R>) =>
      Effect.gen(function* () {
        const existing = (yield* Ref.get(flights)).get(key)
        if (existing) {
          yield* Ref.update(flights, (current) => {
            const next = new Map(current)
            const entry = next.get(key)
            if (entry) next.set(key, { ...entry, callers: entry.callers + 1 })
            return next
          })
          const exit = yield* Deferred.await(existing.deferred)
          return { exit: exit as Exit.Exit<A, E>, sharedWith: existing.callers + 1 }
        }

        const deferred = yield* Deferred.make<Exit.Exit<unknown, unknown>>()
        yield* Ref.update(flights, (current) => new Map(current).set(key, { deferred, callers: 0 }))
        // The leader runs the refresh in its own fiber and publishes the exit only after recording the count.
        const exit = yield* Effect.exit(
          effect.pipe(
            Effect.tap(() =>
              Ref.update(counts, (current) => new Map(current).set(key, (current.get(key) ?? 0) + 1)),
            ),
          ),
        )
        yield* Ref.update(flights, (current) => {
          const next = new Map(current)
          next.delete(key)
          return next
        })
        yield* Deferred.succeed(deferred, exit as Exit.Exit<unknown, unknown>)
        return { exit: exit as Exit.Exit<A, E>, sharedWith: 1 }
      })

    return Service.of({
      run,
      executions: Ref.get(counts),
      inFlight: Effect.map(Ref.get(flights), (current) => current.size),
    })
  }),
)

export const node = makeGlobalNode({ service: Service, layer, deps: [] })
