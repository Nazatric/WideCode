export * as SessionRunnerRetry from "./retry.js"

import { AIError } from "@opencode/ai/effect"
import { Agent } from "@opencode/schema/agent"
import { Model } from "@opencode/schema/model"
import { SessionError } from "@opencode/schema/session-error"
import { Clock, Duration, Effect, Option } from "effect"
import { Bus } from "../../bus.js"
import { ModelRetry } from "../../model-retry.js"
import type { PluginHooks } from "../../plugin/hooks.js"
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

export const policy = (sessionID: SessionSchema.ID) =>
  Effect.gen(function* () {
    const decide = yield* ModelRetry.policy
    // WideCode: the hardcoded retry allowance is only the fallback. When the recovery engine is in the graph, its policy
    // owns the per-class attempt ceiling, and a device that is offline pauses the loop instead of burning attempts.
    const recovery = yield* Effect.serviceOption(RecoveryPolicyState.Service)
    const network = yield* Effect.serviceOption(RecoveryNetwork.Service)
    return (input: Input) =>
      Effect.gen(function* () {
        const next = yield* decide(input)
        if (!next) return { retry: false as const }
        if (Option.isSome(recovery)) {
          const settings = yield* recovery.value.get
          if (settings.enabled) {
            const online = Option.isSome(network) ? yield* network.value.online : true
            const classified = RecoveryClassifier.classify({
              cause: input.cause,
              context: { networkOnline: online, credentialRefreshable: false },
            })
            // The class decides the ceiling: a burst throttle gets several tries, an auth failure gets one.
            if (next.attempt > attemptsBudget(settings, classified.failureClass)) return { retry: false as const }
            if (!online && Option.isSome(network)) yield* network.value.waitOnline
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
    const decide = yield* policy(sessionID)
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
