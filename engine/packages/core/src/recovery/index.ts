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
export { RecoveryObserver } from "./observer.js"

import { Recovery as RecoverySchema } from "@opencode/schema/recovery"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import { Context, Effect, Layer } from "effect"
import { Bus } from "../bus.js"
import { RecoveryHealth } from "./health.js"
import { RecoveryNetwork } from "./network.js"
import { RecoveryOrchestrator } from "./orchestrator.js"
import { RecoveryPolicyState } from "./policy.js"
import { RecoveryReconcile } from "./reconcile.js"
import { RecoveryStore } from "./store.js"

/**
 * The facade the server and the runner talk to: policy editing, provider health, device connectivity, and resuming a
 * paused step. It is a thin composition of the pieces so tests can still use any one of them directly.
 *
 * In the node graph it also owns the last hop of recovery telemetry: the orchestrator's decisions are published as
 * `recovery.*` events on the server's bus, which is the single stream the phone subscribes to.
 */

type Emit = RecoveryOrchestrator.Emit["event"]
type EmitType = Parameters<Emit>[0]

/** Only the fields a recovery event actually carries are forwarded; anything else in the payload is dropped. */
const header = (data: Record<string, unknown>) => ({
  ...(typeof data.sessionID === "string" ? { sessionID: data.sessionID } : {}),
  ...(typeof data.stepID === "string" ? { stepID: data.stepID } : {}),
  ...(typeof data.message === "string" ? { message: data.message } : {}),
  ...(typeof data.failureClass === "string"
    ? { failureClass: data.failureClass as RecoverySchema.FailureClass }
    : {}),
  ...(typeof data.target === "object" && data.target !== null ? { target: data.target as RecoverySchema.Target } : {}),
})

/**
 * Every branch publishes a different payload type, so the union of them cannot be assigned to one `Effect`; the shape
 * that matters to the caller is "best effort, never fails, needs nothing".
 */
const settled = <A, E, R>(effect: Effect.Effect<A, E, R>): Effect.Effect<void, never, never> =>
  Effect.asVoid(effect) as Effect.Effect<void, never, never>

/**
 * The orchestrator's decisions on the server's event stream.
 *
 * The phone subscribes once to `/global/event`; publishing here is what turns a failover, a pause, or a resolution
 * inside a session into the banner, notification, and scheduled wake the app shows. Everything is best-effort: a
 * decision that does not fit its event schema is dropped rather than allowed to fail the step it describes.
 */
export const publish = (bus: Bus.Interface, type: EmitType, data: Record<string, unknown>) =>
  Effect.suspend((): Effect.Effect<void> => {
    const attempt = typeof data.attempt === "number" ? data.attempt : 0
    if (type === "retry_scheduled")
      return settled(
        bus.publish(RecoverySchema.Event.RetryScheduled, {
          ...header(data),
          attempt,
          wakeAtMs: typeof data.wakeAtMs === "number" ? data.wakeAtMs : Date.now(),
          ...(typeof data.reason === "string" ? { reason: data.reason } : {}),
        }),
      )
    if (type === "model_switched")
      return settled(
        bus.publish(RecoverySchema.Event.ModelSwitched, {
          ...header(data),
          attempt,
          ...(typeof data.from === "object" && data.from !== null
            ? { from: data.from as RecoverySchema.Target }
            : {}),
        }),
      )
    if (type === "auth_required")
      return settled(bus.publish(RecoverySchema.Event.AuthRequired, header(data)))
    if (type === "paused_offline") return settled(bus.publish(RecoverySchema.Event.PausedOffline, header(data)))
    if (type === "exhausted") return settled(bus.publish(RecoverySchema.Event.Exhausted, header(data)))
    return settled(bus.publish(RecoverySchema.Event.Resolved, { ...header(data), attempt }))
  }).pipe(Effect.catchCause(() => Effect.void)) as Effect.Effect<void>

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

const build = (emit?: Emit) =>
  Effect.gen(function* () {
    const policy = yield* RecoveryPolicyState.Service
    const health = yield* RecoveryHealth.Service
    const network = yield* RecoveryNetwork.Service
    const orchestrator = yield* RecoveryOrchestrator.Service
    const reconciler = yield* RecoveryReconcile.Service
    // The node hands us the bus; attach it before anything can run a step.
    if (emit) yield* orchestrator.setEmit(emit)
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
  })

export const layer = (options: { readonly emit?: Emit } = {}) => Layer.effect(Service, build(options.emit))

export const node = makeGlobalNode({
  service: Service,
  // The orchestrator only runs inside the server, which owns the bus; tests keep using `layer()` without one.
  layer: Layer.effect(
    Service,
    Effect.gen(function* () {
      const bus = yield* Bus.Service
      return yield* build((type, data) => publish(bus, type, data))
    }),
  ),
  deps: [
    RecoveryStore.node,
    RecoveryHealth.node,
    RecoveryPolicyState.node,
    RecoveryNetwork.node,
    RecoveryOrchestrator.node,
    RecoveryReconcile.node,
    Bus.node,
  ],
})
