export * as RecoveryReconcile from "./reconcile.js"

import { Recovery } from "@opencode/schema/recovery"
import { Clock, Context, Effect, Layer } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import { RecoveryStore } from "./store.js"
import { RecoveryPolicyState } from "./policy.js"
import { RecoveryNetwork } from "./network.js"

/**
 * Boot-time reconciler. Android kills background processes without warning, and an OEM battery manager can kill the
 * server mid-backoff. A step's place in the backoff, the targets it already burned, and the tool calls that already ran
 * all survive in SQLite, so recovery can pick the step up instead of restarting the turn from scratch.
 *
 * A row is resumable when it is younger than `autoResumeOnRestartTtlMs` and its journal is clean. Otherwise the step is
 * parked in `PAUSED_NEEDS_USER`, which the app shows as a resumed banner rather than silently re-running tools.
 */
export interface Result {
  readonly resumed: ReadonlyArray<{ readonly sessionID: string; readonly waitedMs: number }>
  readonly paused: ReadonlyArray<Recovery.SessionState>
  readonly expired: ReadonlyArray<Recovery.SessionState>
}

export interface Interface {
  /**
   * Sweeps unfinished recovery rows. Safe to call on every boot; it is idempotent, and a call can override what
   * releases a step, which is how the server hands the resumed row to its own restart machinery.
   */
  readonly reconcileOnBoot: (options?: Options) => Effect.Effect<Result>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/RecoveryReconciler") {}

export interface Options {
  /**
   * Releases the step. The server passes the session restart machinery; the layer's own option is the default, so a
   * test can observe the sweep without an execution graph.
   */
  readonly resume?: (state: Recovery.SessionState) => Effect.Effect<void>
}

export const layer = (options: Options = {}) =>
  Layer.effect(
    Service,
    Effect.gen(function* () {
      const store = yield* RecoveryStore.Service
      const policy = yield* RecoveryPolicyState.Service
      const network = yield* RecoveryNetwork.Service

      return Service.of({
        reconcileOnBoot: Effect.fn("RecoveryReconciler.reconcileOnBoot")(function* (called?: Options) {
          const release = called?.resume ?? options.resume
          const unfinished = yield* store.unfinishedSessions
          if (unfinished.length === 0) return { resumed: [], paused: [], expired: [] }
          const settings = yield* policy.get
          const now = yield* Clock.currentTimeMillis
          const resumed: Array<{ sessionID: string; waitedMs: number }> = []
          const paused: Array<Recovery.SessionState> = []
          const expired: Array<Recovery.SessionState> = []

          for (const state of unfinished) {
            const age = now - state.updatedAtMs
            if (age > settings.autoResumeOnRestartTtlMs) {
              expired.push(state)
              yield* store.putSession({ ...state, phase: "EXHAUSTED", updatedAtMs: now })
              continue
            }
            // A step paused for the user stays paused: a scripted retry would repeat the same refusal.
            if (state.phase === "PAUSED_NEEDS_USER") {
              paused.push(state)
              continue
            }
            const remaining = Math.max(0, (state.nextWakeAtMs ?? now) - now)
            // Offline after a reboot: wait for the radio rather than burning the step's attempts.
            if (!(yield* network.online)) yield* network.waitOnline
            if (remaining > 0) yield* Effect.sleep(remaining)
            yield* store.putSession({ ...state, phase: "WAITING_RETRY", updatedAtMs: yield* Clock.currentTimeMillis })
            if (release) yield* release(state)
            resumed.push({ sessionID: state.sessionID, waitedMs: remaining })
          }

          return { resumed, paused, expired }
        }),
      })
    }),
  )

export const node = makeGlobalNode({
  service: Service,
  layer: layer(),
  deps: [RecoveryStore.node, RecoveryPolicyState.node, RecoveryNetwork.node],
})
