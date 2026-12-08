export * as SessionRunnerRetry from "./retry.js"

import { AIError } from "@opencode/ai/effect"
import type { RecoveryClassify } from "@opencode/plugin/effect/recovery"
import { Agent } from "@opencode/schema/agent"
import { Model } from "@opencode/schema/model"
import { Recovery as RecoverySchema } from "@opencode/schema/recovery"
import { SessionError } from "@opencode/schema/session-error"
import { Clock, Duration, Effect, Option } from "effect"
import { Bus } from "../../bus.js"
import { ModelRetry } from "../../model-retry.js"
import { PluginHooks } from "../../plugin/hooks.js"
import { SessionEvent } from "../event.js"
import { SessionMessage } from "../message.js"
import { SessionSchema } from "../schema.js"
import { RecoveryClassifier } from "../../recovery/classifier.js"
import { attemptsBudget } from "../../recovery/orchestrator.js"
import { RecoveryNetwork } from "../../recovery/network.js"
import { RecoveryPolicyState } from "../../recovery/policy.js"

interface Input {
  readonly cause: AIError
  readonly error: SessionError.Error
  readonly agent: Agent.ID
  readonly model: Model.Ref
  readonly hook: (event: PluginHooks.Domains["session"]["retry"]) => Effect.Effect<void>
  readonly retry: boolean
}

export interface Decision {
  readonly retry: true
  readonly attempt: number
  readonly delay: number
}

/**
 * What the recovery engine decided that the app should know about.
 *
 * The runner already classifies every failure to pick an attempt ceiling; publishing that decision is what turns the
 * engine's durable state into something the phone can show (a banner, a notification, a wake at the right time) without
 * the app polling `/api/recovery/health`.
 */
export type Observation = {
  readonly kind: "retry_scheduled" | "paused_offline" | "auth_required" | "exhausted"
  readonly failureClass: RecoverySchema.FailureClass
  readonly message: string
  readonly attempt: number
  readonly wakeAtMs?: number
}

export type Observe = (observation: Observation) => Effect.Effect<void>

/**
 * Gives the `recovery.classify` hooks the built-in verdict. A hook may replace it in place — providers whose wording
 * only the plugin's author understands need that — and one that throws leaves the verdict standing, because a broken
 * plugin must never change what the engine does.
 */
const consult = (hooks: Option.Option<PluginHooks.Interface>, event: RecoveryClassify) =>
  Effect.gen(function* () {
    if (Option.isSome(hooks))
      yield* hooks.value
        .trigger("recovery", "classify", event)
        .pipe(Effect.ignoreCause({ log: "Warn", message: "A recovery classify hook failed" }))
    return event.classified
  })

export const policy = (sessionID: SessionSchema.ID, observe: Observe = () => Effect.void) =>
  Effect.gen(function* () {
    const decide = yield* ModelRetry.policy
    // WideCode: the hardcoded retry allowance is only the fallback. When the recovery engine is in the graph, its policy
    // owns the per-class attempt ceiling, and a device that is offline pauses the loop instead of burning attempts.
    const recovery = yield* Effect.serviceOption(RecoveryPolicyState.Service)
    const network = yield* Effect.serviceOption(RecoveryNetwork.Service)
    const hooks = yield* Effect.serviceOption(PluginHooks.Service)
    return (input: Input) =>
      Effect.gen(function* () {
        const next = yield* decide(input)
        if (!next) return { retry: false as const }
        if (Option.isSome(recovery)) {
          const settings = yield* recovery.value.get
          if (settings.enabled) {
            const online = Option.isSome(network) ? yield* network.value.online : true
            const target: RecoverySchema.Target = {
              providerID: input.model.providerID,
              modelID: input.model.id,
            }
            const classified = yield* consult(hooks, {
              sessionID,
              target,
              message: input.cause.reason?.message ?? String(input.cause),
              ...(input.cause.reason?.http?.status === undefined ? {} : { status: input.cause.reason.http.status }),
              classified: RecoveryClassifier.classify({
                cause: input.cause,
                context: { networkOnline: online, credentialRefreshable: false },
                target,
              }),
            })
            const observation = {
              failureClass: classified.failureClass,
              message: classified.message,
              attempt: next.attempt,
            }
            if (!online && Option.isSome(network)) {
              yield* observe({ ...observation, kind: "paused_offline" })
              yield* network.value.waitOnline
            }
            // The class decides the ceiling: a burst throttle gets several tries, an auth failure gets one.
            if (next.attempt > attemptsBudget(settings, classified.failureClass)) {
              const terminal =
                classified.failureClass === "AUTH_TERMINAL" || classified.failureClass === "BILLING_OR_HARD_QUOTA"
              yield* observe({ ...observation, kind: terminal ? "auth_required" : "exhausted" })
              return { retry: false as const }
            }
            if (next.retry) {
              const now = yield* Clock.currentTimeMillis
              yield* observe({ ...observation, kind: "retry_scheduled", wakeAtMs: now + next.delay })
            }
          }
        }
        const event: PluginHooks.Domains["session"]["retry"] = {
          sessionID,
          agent: input.agent,
          model: input.model,
          error: input.error,
          attempt: next.attempt,
          decision: next.retry ? { retry: true, delay: next.delay } : { retry: false },
        }
        yield* input.hook(event)
        if (!event.decision.retry) return event.decision
        const normalized =
          Number.isFinite(event.decision.delay) && event.decision.delay >= 0
            ? Math.ceil(event.decision.delay)
            : next.delay
        return { retry: true as const, attempt: next.attempt, delay: normalized }
      })
  })

export const make = (bus: Bus.Interface, sessionID: SessionSchema.ID) =>
  Effect.gen(function* () {
    // The durable state and the phone both learn about a decision here, once, at the moment it is taken.
    const observe: Observe = (observation) =>
      Effect.gen(function* () {
        if (observation.kind === "retry_scheduled")
          return yield* bus.publish(RecoverySchema.Event.RetryScheduled, {
            sessionID,
            failureClass: observation.failureClass,
            message: observation.message,
            attempt: observation.attempt,
            wakeAtMs: observation.wakeAtMs ?? 0,
          })
        if (observation.kind === "paused_offline")
          return yield* bus.publish(RecoverySchema.Event.PausedOffline, {
            sessionID,
            failureClass: observation.failureClass,
            message: observation.message,
          })
        if (observation.kind === "auth_required")
          return yield* bus.publish(RecoverySchema.Event.AuthRequired, {
            sessionID,
            failureClass: observation.failureClass,
            message: observation.message,
          })
        return yield* bus.publish(RecoverySchema.Event.Exhausted, {
          sessionID,
          failureClass: observation.failureClass,
          message: observation.message,
        })
      })
    const decide = yield* policy(sessionID, observe)
    const wait = (input: {
      readonly decision: Decision
      readonly assistantMessageID: SessionMessage.ID
      readonly error: SessionError.Error
    }) =>
      Effect.gen(function* () {
        const scheduled = yield* Clock.currentTimeMillis
        yield* bus.publish(SessionEvent.RetryScheduled, {
          sessionID,
          assistantMessageID: input.assistantMessageID,
          attempt: input.decision.attempt,
          at: scheduled + input.decision.delay,
          error: input.error,
        })
        const remaining = Math.max(0, scheduled + input.decision.delay - (yield* Clock.currentTimeMillis))
        yield* Effect.sleep(Duration.millis(remaining))
      })
    return { decide, wait }
  })
