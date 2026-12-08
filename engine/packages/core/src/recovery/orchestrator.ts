export * as RecoveryOrchestrator from "./orchestrator.js"

import { Recovery } from "@opencode/schema/recovery"
import { Cause, Clock, Context, Deferred, Effect, Layer, Ref } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import { RecoveryClassifier } from "./classifier.js"
import { RecoveryHealth } from "./health.js"
import { RecoveryFallback } from "./fallback.js"
import { RecoveryAuth } from "./auth-recovery.js"
import { RecoveryStore } from "./store.js"
import { RecoveryPolicyState } from "./policy.js"
import { RecoveryNetwork } from "./network.js"

/**
 * The orchestrator owns the decision matrix and the four hard loop ceilings:
 *
 * 1. `maxAttemptsPerTarget` per failure class, held in the durable session state,
 * 2. `maxElapsedMsPerStep` for the whole step, measured from the first failure,
 * 3. DAG-enforced `visitedTargets`, so a fallback chain can never cycle, and
 * 4. `maxCompactionRetries` (2) for context overflow.
 *
 * It never re-runs a completed tool call, and it never lets a partially streamed attempt leak into the session: the
 * attempt is discarded by id before the next one starts.
 */
export const MAX_COMPACTION_RETRIES = 2

export interface Emit {
  /** Publishes a `recovery.*` event on the server's SSE bus. */
  readonly event: (
    type:
      | "retry_scheduled"
      | "model_switched"
      | "auth_required"
      | "paused_offline"
      | "exhausted"
      | "resolved",
    data: Record<string, unknown>,
  ) => Effect.Effect<void>
}

export interface Step {
  readonly sessionID: string
  readonly stepID: string
  readonly target: Recovery.Target
  readonly requirement: RecoveryFallback.Requirement
  /** Whether the target's credential can be renewed without a human. */
  readonly credentialRefreshable: boolean
  /** Compacts the conversation and returns the new estimated prompt size; `undefined` means compaction failed. */
  readonly compact?: Effect.Effect<number | undefined>
  /** Renews the credential behind `connectionID`; shared with every concurrent step through single-flight. */
  readonly refreshCredential?: Effect.Effect<void, unknown>
  readonly connectionID?: string
}

export class Exhausted extends Error {
  readonly failure: Recovery.ClassifiedFailure
  constructor(failure: Recovery.ClassifiedFailure) {
    super(`recovery exhausted: ${failure.message}`)
    this.name = "RecoveryExhausted"
    this.failure = failure
  }
}

/** The step cannot proceed without a human: re-authenticate, replace a key, or add credit. */
export class NeedsUser extends Error {
  readonly failure: Recovery.ClassifiedFailure
  constructor(failure: Recovery.ClassifiedFailure) {
    super(failure.message)
    this.name = "RecoveryNeedsUser"
    this.failure = failure
  }
}

export interface Interface {
  /**
   * Runs one session step with recovery. `attempt` is the real model call for a given target; it is re-run only under
   * the ceilings above, and any attempt that failed after producing output is discarded first.
   */
  readonly execute: <A, E>(
    step: Step,
    attempt: (input: { readonly target: Recovery.Target; readonly attemptID: string }) => Effect.Effect<A, E>,
  ) => Effect.Effect<A, E | Exhausted | NeedsUser>
  /** Tool idempotency: `true` when this exact call already completed and must not run again. */
  readonly toolCompleted: (input: {
    readonly sessionID: string
    readonly stepID: string
    readonly toolCallID: string
  }) => Effect.Effect<boolean>
  readonly recordToolCompletion: (input: {
    readonly sessionID: string
    readonly stepID: string
    readonly toolCallID: string
  }) => Effect.Effect<void>
  /** Records a discarded attempt so its partial output is never replayed or shown. */
  readonly discardAttempt: (input: {
    readonly sessionID: string
    readonly stepID: string
    readonly attemptID: string
  }) => Effect.Effect<void>
  readonly state: (sessionID: string) => Effect.Effect<Recovery.SessionState | undefined>
  /** Releases a step that is paused for the user, without waiting for the next scheduled wake. */
  readonly signal: (sessionID: string) => Effect.Effect<void>
  /**
   * Attaches the event sink after construction. The node graph builds the orchestrator before the bus-backed
   * `Recovery` service exists, so the sink cannot be a constructor option there.
   */
  readonly setEmit: (emit: Emit["event"]) => Effect.Effect<void>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/RecoveryOrchestrator") {}

export interface Options {
  readonly emit?: Emit["event"]
  /** Tests advance this instead of sleeping; the default is a real sleep. */
  readonly sleep?: (millis: number) => Effect.Effect<void>
}

export const attemptsBudget = (policy: Recovery.ResolvedPolicy, failureClass: Recovery.FailureClass) => {
  switch (failureClass) {
    case "RATE_LIMIT_TRANSIENT":
      return policy.maxAttemptsPerTarget.rateLimit
    case "NETWORK_TRANSIENT":
      return policy.maxAttemptsPerTarget.network
    case "AUTH_RECOVERABLE":
      return policy.maxAttemptsPerTarget.auth
    default:
      return policy.maxAttemptsPerTarget.outage
  }
}

export const layer = (options: Options = {}) =>
  Layer.effect(
    Service,
    Effect.gen(function* () {
      const store = yield* RecoveryStore.Service
      const health = yield* RecoveryHealth.Service
      const auth = yield* RecoveryAuth.Service
      const policyState = yield* RecoveryPolicyState.Service
      const network = yield* RecoveryNetwork.Service
      const emitRef = yield* Ref.make<Emit["event"]>(options.emit ?? (() => Effect.void))
      // Always read the current sink: `setEmit` may attach (or replace) it after this layer is built.
      const emit = (type: Parameters<Emit["event"]>[0], data: Record<string, unknown>) =>
        Effect.flatMap(Ref.get(emitRef), (sink) => sink(type, data))
      const sleep = options.sleep ?? ((millis: number) => Effect.sleep(millis))
      // A wake-up signal per session: the resume route and a reconnect both release a paused step.
      const wakes = yield* Ref.make(new Map<string, Deferred.Deferred<void>>())

      const signal = (sessionID: string) =>
        Effect.gen(function* () {
          const deferred = (yield* Ref.get(wakes)).get(sessionID)
          if (deferred) yield* Deferred.succeed(deferred, undefined)
          yield* Ref.update(wakes, (current) => {
            const next = new Map(current)
            next.delete(sessionID)
            return next
          })
        })

      const execute = <A, E>(step: Step, attempt: (input: { readonly target: Recovery.Target; readonly attemptID: string }) => Effect.Effect<A, E>) =>
        Effect.gen(function* () {
          const policy = yield* policyState.get
          const started = yield* Clock.currentTimeMillis
          let state: Recovery.SessionState = (yield* store.getSession(step.sessionID)) ?? {
            sessionID: step.sessionID,
            stepID: step.stepID,
            originalModelRef: step.target,
            activeModelRef: step.target,
            phase: "WAITING_RETRY",
            attempt: 0,
            visitedTargets: [],
            updatedAtMs: started,
          }
          let target = state.activeModelRef
          // The estimate shrinks as compaction succeeds, so keep it mutable for this step.
          const requirement = { ...step.requirement }
          let compactions = 0
          let attempts = state.attempt
          const perTarget = new Map<string, number>()

          const persist = (patch: Partial<Recovery.SessionState>) =>
            Effect.gen(function* () {
              state = { ...state, ...patch, updatedAtMs: yield* Clock.currentTimeMillis }
              yield* store.putSession(state)
            })

          const exhausted = (failure: Recovery.ClassifiedFailure) =>
            Effect.gen(function* () {
              yield* persist({ phase: "EXHAUSTED", lastError: failure })
              yield* emit("exhausted", {
                sessionID: step.sessionID,
                stepID: step.stepID,
                target,
                failureClass: failure.failureClass,
                message: failure.message,
              })
              return yield* Effect.fail(new Exhausted(failure))
            })

          /** Waits out a delay, but stops waiting the moment the device goes offline and resumes on reconnect. */
          const waitThrough = (millis: number) =>
            Effect.gen(function* () {
              if (millis > 0) yield* sleep(millis)
              while (!(yield* network.online)) {
                yield* persist({ phase: "PAUSED_OFFLINE", nextWakeAtMs: undefined })
                yield* emit("paused_offline", { sessionID: step.sessionID, stepID: step.stepID, target })
                // Either a reconnect or an explicit resume wakes the step; both are connectivity signals.
                yield* network.waitOnline
                yield* persist({ phase: "WAITING_RETRY" })
              }
            })

          while (true) {
            const now = yield* Clock.currentTimeMillis
            // `0` means "no retries", not "no attempt": the step still gets to try once.
            if (policy.maxElapsedMsPerStep === 0 && attempts > 0)
              return yield* exhausted(
                state.lastError ?? {
                  failureClass: "PROVIDER_OUTAGE",
                  action: "exhausted",
                  message: "recovery is disabled for this step",
                },
              )

            // Pre-flight context check (#46164): a prompt that cannot fit the target's window is compacted before a
            // call is spent on a guaranteed 400, and a compaction that cannot help fails over to a larger window.
            const capability = yield* policyState.capabilitiesFor(target)
            if (
              capability !== undefined &&
              requirement.estimatedPromptTokens > capability.contextLimit &&
              step.compact !== undefined &&
              compactions < MAX_COMPACTION_RETRIES
            ) {
              compactions += 1
              yield* persist({ phase: "COMPACTING" })
              const estimated = yield* step.compact
              if (estimated !== undefined && estimated < requirement.estimatedPromptTokens) {
                requirement.estimatedPromptTokens = estimated
                attempts += 1
                continue
              }
            }

            const attemptID = `${step.stepID}:${attempts + 1}:${Recovery.targetKey(target)}`
            const result = yield* Effect.exit(attempt({ target, attemptID }))
            if (result._tag === "Success") {
              yield* health.recordSuccess(target)
              yield* persist({ phase: "RESOLVED", activeModelRef: target, attempt: attempts })
              yield* store.deleteSession(step.sessionID)
              yield* emit("resolved", { sessionID: step.sessionID, stepID: step.stepID, target, attempt: attempts })
              return result.value
            }

            // The classifier consumes the failure itself, not the fiber's cause wrapper.
            const failure = RecoveryClassifier.classify({
              cause: Cause.squash(result.cause),
              context: {
                networkOnline: yield* network.online,
                credentialRefreshable: step.credentialRefreshable,
              },
              target,
            })
            // The attempt produced output that must not reach the session or be replayed.
            yield* store.discardAttempt({ sessionID: step.sessionID, stepID: step.stepID, attemptID })
            yield* health.recordFailure({ target, failure })
            yield* persist({
              phase:
                failure.action === "pause_offline"
                  ? "PAUSED_OFFLINE"
                  : failure.action === "await_user"
                    ? "PAUSED_NEEDS_USER"
                    : "WAITING_RETRY",
              lastError: failure,
              attempt: attempts,
            })

            // The action starts as the classifier's decision and is only ever narrowed below.
            let action = failure.action
            if (action === "await_user" || (failure.failureClass === "AUTH_TERMINAL" && !step.credentialRefreshable)) {
              yield* emit("auth_required", {
                sessionID: step.sessionID,
                stepID: step.stepID,
                target,
                failureClass: failure.failureClass,
                message: failure.message,
              })
              return yield* Effect.fail(new NeedsUser(failure))
            }

            if (action === "refresh_credential" && step.refreshCredential) {
              yield* persist({ phase: "AUTH_REFRESH" })
              const outcome = yield* auth.run(
                step.connectionID ?? Recovery.targetKey(target),
                step.refreshCredential as Effect.Effect<void, unknown>,
              )
              if (outcome.exit._tag === "Success") {
                attempts += 1
                continue
              }
              yield* emit("auth_required", {
                sessionID: step.sessionID,
                stepID: step.stepID,
                target,
                failureClass: "AUTH_TERMINAL",
                message: failure.message,
              })
              return yield* Effect.fail(new NeedsUser({ ...failure, failureClass: "AUTH_TERMINAL" }))
            }

            if (action === "compact") {
              if (step.compact === undefined || compactions >= MAX_COMPACTION_RETRIES) {
                // Compaction cannot help any further: try a larger-context target instead.
                action = "failover"
              } else {
                compactions += 1
                yield* persist({ phase: "COMPACTING" })
                const estimated = yield* step.compact
                if (estimated !== undefined) {
                  // The compacted history fits: retry the same target now.
                  attempts += 1
                  continue
                }
                action = "failover"
              }
            }

            if (action === "pause_offline") {
              yield* waitThrough(0)
              attempts += 1
              continue
            }

            const budget = attemptsBudget(policy, failure.failureClass)
            const spent = (perTarget.get(Recovery.targetKey(target)) ?? 0) + 1
            perTarget.set(Recovery.targetKey(target), spent)
            const elapsed = now - started
            const withinCeilings = spent < budget && elapsed < policy.maxElapsedMsPerStep
            const retrySameTarget =
              action === "retry" ||
              (action === "wait_then_retry" &&
                withinCeilings &&
                (failure.retryAfterMs ?? 0) <= policy.fastFallbackThresholdMs)

            if (retrySameTarget) {
              const delay = failure.retryAfterMs ?? Math.min(1_000 * 2 ** (spent - 1), 30_000)
              const wakeAtMs = now + delay
              yield* persist({ phase: "WAITING_RETRY", nextWakeAtMs: wakeAtMs, attempt: attempts })
              yield* emit("retry_scheduled", {
                sessionID: step.sessionID,
                stepID: step.stepID,
                target,
                attempt: attempts + 1,
                wakeAtMs,
                failureClass: failure.failureClass,
              })
              yield* waitThrough(delay)
              attempts += 1
              continue
            }

            // Fail over. A target already visited for this step is never revisited.
            const next = yield* RecoveryFallback.resolve({
              policy,
              current: target,
              visited: [...state.visitedTargets, target],
              requirement,
              networkOnline: yield* network.online,
              capabilities: (target) => policyState.capabilitiesFor(target),
              allow: health.allow,
            })
            if (next === undefined || withinCeilings === false) {
              // Nothing else is authorized or healthy. An outage still deserves the same target's retry budget,
              // because a 529 usually clears in seconds.
              if (spent < budget && elapsed < policy.maxElapsedMsPerStep && failure.action !== "exhausted") {
                const delay = failure.retryAfterMs ?? Math.min(1_000 * 2 ** (spent - 1), 30_000)
                const wakeAtMs = now + delay
                yield* persist({ phase: "WAITING_RETRY", nextWakeAtMs: wakeAtMs, attempt: attempts })
                yield* emit("retry_scheduled", {
                  sessionID: step.sessionID,
                  stepID: step.stepID,
                  target,
                  attempt: attempts + 1,
                  wakeAtMs,
                  failureClass: failure.failureClass,
                })
                yield* waitThrough(delay)
                attempts += 1
                continue
              }
              return yield* exhausted(failure)
            }
            yield* persist({
              phase: "SWITCHING_TARGET",
              activeModelRef: next,
              visitedTargets: [...state.visitedTargets, target],
            })
            yield* emit("model_switched", {
              sessionID: step.sessionID,
              stepID: step.stepID,
              from: target,
              target: next,
              attempt: attempts + 1,
              failureClass: failure.failureClass,
            })
            target = next
            attempts += 1
          }
        })

      return Service.of({
        execute,
        toolCompleted: store.toolCompleted,
        recordToolCompletion: store.recordTool,
        discardAttempt: store.discardAttempt,
        state: store.getSession,
        signal,
        setEmit: (next) => Ref.set(emitRef, next),
      })
    }),
  )

export const node = makeGlobalNode({
  service: Service,
  layer: layer(),
  deps: [
    RecoveryStore.node,
    RecoveryHealth.node,
    RecoveryAuth.node,
    RecoveryPolicyState.node,
    RecoveryNetwork.node,
  ],
})
