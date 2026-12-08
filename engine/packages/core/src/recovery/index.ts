export * as Recovery from "./index.js"
export { RecoveryClassifier } from "./classifier.js"
export { RecoveryStore } from "./store.js"
export { RecoveryHealth } from "./health.js"
export { RecoveryFallback } from "./fallback.js"
export { RecoveryAuth } from "./auth-recovery.js"
export { RecoveryOrchestrator } from "./orchestrator.js"
export { RecoveryReconcile } from "./reconcile.js"
export { RecoveryPolicyState } from "./policy.js"
export { RecoveryNetwork } from "./network.js"

import { Recovery as RecoverySchema } from "@opencode/schema/recovery"
import { Context, Effect, Layer } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import { RecoveryHealth } from "./health.js"
import { RecoveryNetwork } from "./network.js"
import { RecoveryOrchestrator } from "./orchestrator.js"
import { RecoveryPolicyState } from "./policy.js"
import { RecoveryReconcile } from "./reconcile.js"
import { RecoveryStore } from "./store.js"

/**
 * The facade the server and the runner talk to: policy editing, provider health, device connectivity, and resuming a
 * paused step. It is a thin composition of the pieces so tests can still use any one of them directly.
 */
export interface Interface {
  readonly policy: Effect.Effect<RecoverySchema.ResolvedPolicy>
  readonly updatePolicy: (policy: RecoverySchema.Policy) => Effect.Effect<RecoverySchema.ResolvedPolicy>
  readonly health: Effect.Effect<RecoverySchema.HealthResponse>
  readonly resetHealth: (targetKey?: string) => Effect.Effect<void>
  readonly setNetworkState: (
    payload: RecoverySchema.NetworkStatePayload,
  ) => Effect.Effect<{ readonly online: boolean; readonly metered?: boolean; readonly paused: boolean }>
  readonly resumeSession: (sessionID: string) => Effect.Effect<void>
  readonly state: (sessionID: string) => Effect.Effect<RecoverySchema.SessionState | undefined>
  readonly reconcileOnBoot: RecoveryReconcile.Interface["reconcileOnBoot"]
}

export class Service extends Context.Service<Service, Interface>()("@opencode/Recovery") {}

export const layer = (options: { readonly emit?: RecoveryOrchestrator.Options["emit"] } = {}) =>
  Layer.effect(
    Service,
    Effect.gen(function* () {
      const policy = yield* RecoveryPolicyState.Service
      const health = yield* RecoveryHealth.Service
      const network = yield* RecoveryNetwork.Service
      const orchestrator = yield* RecoveryOrchestrator.Service
      const reconciler = yield* RecoveryReconcile.Service
      return Service.of({
        policy: policy.get,
        updatePolicy: policy.update,
        health: Effect.gen(function* () {
          const state = yield* network.state
          return {
            online: state.online,
            metered: state.metered,
            targets: yield* health.all,
          }
        }),
        resetHealth: (targetKey) => health.reset(targetKey),
        setNetworkState: Effect.fn("Recovery.setNetworkState")(function* (payload) {
          yield* network.set(payload)
          return { online: payload.online, metered: payload.metered, paused: !payload.online }
        }),
        resumeSession: (sessionID) => orchestrator.signal(sessionID),
        state: orchestrator.state,
        reconcileOnBoot: reconciler.reconcileOnBoot,
      })
    }),
  )

export const node = makeGlobalNode({
  service: Service,
  layer: layer(),
  deps: [
    RecoveryStore.node,
    RecoveryHealth.node,
    RecoveryPolicyState.node,
    RecoveryNetwork.node,
    RecoveryOrchestrator.node,
    RecoveryReconcile.node,
  ],
})
