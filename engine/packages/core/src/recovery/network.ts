export * as RecoveryNetwork from "./network.js"

import { Recovery } from "@opencode/schema/recovery"
import { ConfigRecovery } from "@opencode/schema/config/recovery"
import { Context, Deferred, Effect, Layer, Ref } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"

/**
 * The device's connectivity, as reported by Android's `ConnectivityManager`. Backoff consults it before spending an
 * attempt, and a step that is waiting pauses instead of polling a radio that is off.
 */
export interface Interface {
  readonly state: Effect.Effect<{ readonly online: boolean; readonly metered: boolean }>
  readonly online: Effect.Effect<boolean>
  /** Replaces the believed state; `true` releases every waiter. */
  readonly set: (payload: Recovery.NetworkStatePayload) => Effect.Effect<void>
  /** Completes when the device is online, immediately when it already is. */
  readonly waitOnline: Effect.Effect<void>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/RecoveryNetwork") {}

export const layer = (initial: { readonly online: boolean; readonly metered: boolean } = { online: true, metered: false }) =>
  Layer.effect(
    Service,
    Effect.gen(function* () {
      const current = yield* Ref.make(initial)
      const gate = yield* Ref.make<Deferred.Deferred<void>>(yield* Deferred.make<void>())
      // A device that starts offline starts with an unreleased gate; an online one starts released.
      if (initial.online) yield* Deferred.succeed(yield* Ref.get(gate), undefined)
      return Service.of({
        state: Ref.get(current),
        online: Effect.map(Ref.get(current), (state) => state.online),
        set: Effect.fn("RecoveryNetwork.set")(function* (payload) {
          yield* Ref.set(current, { online: payload.online, metered: payload.metered ?? false })
          if (!payload.online) {
            // Replace the gate so waiters of the *next* reconnect get a fresh one.
            yield* Ref.set(gate, yield* Deferred.make<void>())
            return
          }
          yield* Deferred.succeed(yield* Ref.get(gate), undefined)
        }),
        waitOnline: Effect.gen(function* () {
          if ((yield* Ref.get(current)).online) return
          yield* Deferred.await(yield* Ref.get(gate))
        }),
      })
    }),
  )

export const node = makeGlobalNode({ service: Service, layer: layer(), deps: [] })
export const defaults = ConfigRecovery.Defaults
