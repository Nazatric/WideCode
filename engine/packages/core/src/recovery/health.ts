export * as RecoveryHealth from "./health.js"

import { Recovery } from "@opencode/schema/recovery"
import { Clock, Context, Effect, Layer, Ref } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import { ConfigRecovery } from "@opencode/schema/config/recovery"
import { RecoveryStore } from "./store.js"

/**
 * The shared provider health registry. One circuit breaker per `(providerID, accountID, modelID)`, held in a mutable Ref
 * for lock-free reads and persisted to SQLite on every transition, so parallel subagents and separate sessions all see
 * the same cooldown. WideCode never re-probes a target that another session just proved dead.
 */
export interface Interface {
  readonly snapshot: (targetKey: string) => Effect.Effect<Recovery.ProviderHealthSnapshot | undefined>
  readonly all: Effect.Effect<ReadonlyArray<Recovery.ProviderHealthSnapshot>>
  /**
   * Whether a target may be attempted now: `CLOSED` always may; `OPEN` may once its cooldown expired (which moves it to
   * `HALF_OPEN`); `HALF_OPEN` may while it still has probes left.
   */
  readonly allow: (targetKey: string) => Effect.Effect<boolean>
  readonly recordFailure: (input: {
    readonly target: Recovery.Target
    readonly failure: Recovery.ClassifiedFailure
  }) => Effect.Effect<Recovery.ProviderHealthSnapshot>
  readonly recordSuccess: (target: Recovery.Target) => Effect.Effect<void>
  readonly reset: (targetKey?: string) => Effect.Effect<void>
  /** Milliseconds until this target is worth trying again, `0` when it may be tried now. */
  readonly cooldownRemaining: (targetKey: string) => Effect.Effect<number>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/RecoveryHealth") {}

export interface Options {
  readonly breakers?: Recovery.ResolvedPolicy["circuitBreaker"]
}

const DEFAULT_BACKOFF_MS = 60_000

/** The cooldown a failure earns: its advertised reset when the provider named one, otherwise a bounded backoff. */
export const cooldownFor = (
  failure: Recovery.ClassifiedFailure,
  consecutiveFailures: number,
  now: number,
): number | undefined => {
  if (failure.failureClass === "BILLING_OR_HARD_QUOTA") return undefined
  if (failure.resetAtMs !== undefined) return Math.max(now, failure.resetAtMs)
  if (failure.retryAfterMs !== undefined) return now + failure.retryAfterMs
  switch (failure.failureClass) {
    case "QUOTA_WINDOW_EXHAUSTED":
      // The provider named a spent window but no reset; a conservative window beats hammering a dead quota.
      return now + 60 * 60_000
    case "AUTH_RECOVERABLE":
    case "AUTH_TERMINAL":
      return now + 5 * 60_000
    case "MODEL_UNAVAILABLE":
      return now + 24 * 60 * 60_000
    case "PROVIDER_OUTAGE":
      return now + Math.min(DEFAULT_BACKOFF_MS * 2 ** Math.max(0, consecutiveFailures - 1), 15 * 60_000)
    default:
      return undefined
  }
}

export const layer = (options: Options = {}) =>
  Layer.effect(
    Service,
    Effect.gen(function* () {
      const store = yield* RecoveryStore.Service
      const breakers = options.breakers ?? ConfigRecovery.Defaults.circuitBreaker
      const persisted = yield* store.allHealth
      const state = yield* Ref.make(new Map(persisted.map((snapshot) => [snapshot.targetKey, snapshot] as const)))
      // Probes used while HALF_OPEN, per target; runtime-only, so a restart grants a fresh probe.
      const probes = yield* Ref.make(new Map<string, number>())

      const put = Effect.fnUntraced(function* (snapshot: Recovery.ProviderHealthSnapshot) {
        yield* Ref.update(state, (current) => new Map(current).set(snapshot.targetKey, snapshot))
        yield* store.putHealth(snapshot)
        return snapshot
      })

      const allow = Effect.fn("RecoveryHealth.allow")(function* (targetKey) {
        const now = yield* Clock.currentTimeMillis
        const snapshot = (yield* Ref.get(state)).get(targetKey)
        if (snapshot === undefined) return true
        if (snapshot.circuitState === "CLOSED") return true
        if (snapshot.cooldownUntilMs !== undefined && snapshot.cooldownUntilMs > now) return false
        if (snapshot.circuitState === "OPEN") {
          // The cooldown elapsed: let exactly one probe through.
          yield* put({ ...snapshot, circuitState: "HALF_OPEN", updatedAtMs: now })
          yield* Ref.update(probes, (current) => new Map(current).set(targetKey, 0))
          return true
        }
        const used = (yield* Ref.get(probes)).get(targetKey) ?? 0
        return used < breakers.halfOpenMaxProbes
      })

      return Service.of({
        snapshot: (targetKey) => Effect.map(Ref.get(state), (current) => current.get(targetKey)),
        all: Effect.map(Ref.get(state), (current) => [...current.values()].sort((a, b) => a.targetKey.localeCompare(b.targetKey))),
        allow,
        recordFailure: Effect.fn("RecoveryHealth.recordFailure")(function* (input) {
          const now = yield* Clock.currentTimeMillis
          const key = Recovery.targetKey(input.target)
          const current = (yield* Ref.get(state)).get(key)
          const consecutiveFailures = (current?.consecutiveFailures ?? 0) + 1
          const cooldownUntilMs = cooldownFor(input.failure, consecutiveFailures, now)
          const wasHalfOpen = current?.circuitState === "HALF_OPEN"
          if (wasHalfOpen) yield* Ref.update(probes, (map) => new Map(map).set(key, (map.get(key) ?? 0) + 1))
          // A spent window, a broken credential, or a retired model is dead now, not after three more probes; a burst
          // throttle is not, because the same target is expected to work again within seconds.
          const immediatelyOpen =
            input.failure.failureClass === "QUOTA_WINDOW_EXHAUSTED" ||
            input.failure.failureClass === "BILLING_OR_HARD_QUOTA" ||
            input.failure.failureClass === "AUTH_RECOVERABLE" ||
            input.failure.failureClass === "AUTH_TERMINAL" ||
            input.failure.failureClass === "MODEL_UNAVAILABLE"
          const opens = wasHalfOpen || immediatelyOpen || consecutiveFailures >= breakers.failureThreshold
          return yield* put({
            targetKey: key,
            circuitState: opens ? "OPEN" : "CLOSED",
            consecutiveFailures,
            ...(cooldownUntilMs === undefined ? {} : { cooldownUntilMs }),
            lastFailureClass: input.failure.failureClass,
            lastErrorSummary: input.failure.message.slice(0, 500),
            updatedAtMs: now,
          })
        }),
        recordSuccess: Effect.fn("RecoveryHealth.recordSuccess")(function* (target) {
          const key = Recovery.targetKey(target)
          const current = (yield* Ref.get(state)).get(key)
          yield* Ref.update(probes, (map) => {
            const next = new Map(map)
            next.delete(key)
            return next
          })
          if (current === undefined) return
          yield* put({
            targetKey: key,
            circuitState: "CLOSED",
            consecutiveFailures: 0,
            updatedAtMs: yield* Clock.currentTimeMillis,
          })
        }),
        reset: Effect.fn("RecoveryHealth.reset")(function* (targetKey) {
          yield* Ref.update(state, (current) => {
            if (targetKey === undefined) return new Map()
            const next = new Map(current)
            next.delete(targetKey)
            return next
          })
          yield* Ref.update(probes, () => new Map())
          yield* store.deleteHealth(targetKey)
        }),
        cooldownRemaining: Effect.fn("RecoveryHealth.cooldownRemaining")(function* (targetKey) {
          const now = yield* Clock.currentTimeMillis
          const snapshot = (yield* Ref.get(state)).get(targetKey)
          if (snapshot?.cooldownUntilMs === undefined) return 0
          return Math.max(0, snapshot.cooldownUntilMs - now)
        }),
      })
    }),
  )

export const defaultLayer = layer()

export const node = makeGlobalNode({ service: Service, layer: defaultLayer, deps: [RecoveryStore.node] })
