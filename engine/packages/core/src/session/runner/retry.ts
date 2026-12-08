export * as SessionRunnerRetry from "./retry.js"

import { AIError } from "@opencode/ai/effect"
import type { RecoveryBeforeFallback, RecoveryClassify } from "@opencode/plugin/effect/recovery"
import { Agent } from "@opencode/schema/agent"
import { Model } from "@opencode/schema/model"
import { Recovery as RecoverySchema } from "@opencode/schema/recovery"
import { SessionError } from "@opencode/schema/session-error"
import { Clock, Duration, Effect, Exit, Option } from "effect"
import { Bus } from "../../bus.js"
import { ModelRetry } from "../../model-retry.js"
import { PluginHooks } from "../../plugin/hooks.js"
import { SessionEvent } from "../event.js"
import { SessionMessage } from "../message.js"
import { SessionSchema } from "../schema.js"
import { RecoveryClassifier } from "../../recovery/classifier.js"
import { RecoveryFallback } from "../../recovery/fallback.js"
import { RecoveryHealth } from "../../recovery/health.js"
import { RecoveryStore } from "../../recovery/store.js"
import { RecoveryAuth } from "../../recovery/auth-recovery.js"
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
  /** The step's number, so a fallback decision can name it in its event and its hook. */
  readonly step?: number
  /** What the step needs from a target; without it there is nothing to fail over to. */
  readonly requirement?: RecoveryFallback.Requirement
  /** Whether the target's credential can be renewed without a human (an OAuth grant with a refresh method). */
  readonly credentialRefreshable?: boolean
  /** Renews that credential; concurrent steps share one execution through `RecoveryAuth`. */
  readonly refreshCredential?: Effect.Effect<boolean, unknown>
  /** Identity of the credential's flight, so every subagent on the same token joins the same refresh. */
  readonly connectionID?: string
}

export interface Decision {
  readonly retry: true
  readonly attempt: number
  readonly delay: number
  /** Set when the step must continue on another target instead of retrying this one. */
  readonly switchTo?: RecoverySchema.Target
}

/**
 * What the recovery engine decided that the app should know about.
 *
 * The runner already classifies every failure to pick an attempt ceiling; publishing that decision is what turns the
 * engine's durable state into something the phone can show (a banner, a notification, a wake at the right time) without
 * the app polling `/api/recovery/health`.
 */
export type Observation = {
  readonly kind: "retry_scheduled" | "paused_offline" | "auth_required" | "exhausted" | "model_switched"
  readonly failureClass: RecoverySchema.FailureClass
  readonly message: string
  readonly attempt: number
  readonly wakeAtMs?: number
  /** For `model_switched`: the target the step moves away from. */
  readonly from?: RecoverySchema.Target
  /** For `model_switched`: the target the step continues on. */
  readonly target?: RecoverySchema.Target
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

/**
 * Renews the failing target's credential once, through the single-flight registry when it is in the graph, so a fan-out
 * of subagents on one expired token makes one call to the identity provider rather than one each.
 */
const renew = (
  auth: Option.Option<RecoveryAuth.Interface>,
  key: string,
  effect: Effect.Effect<boolean, unknown>,
) =>
  Effect.gen(function* () {
    if (Option.isNone(auth)) return yield* effect.pipe(Effect.orElseSucceed(() => false))
    const outcome = yield* auth.value.run(key, effect)
    return Exit.isSuccess(outcome.exit) && outcome.exit.value === true
  })

/**
 * Picks the target a spent step continues on, and lets the `recovery.beforeFallback` hooks have their say.
 *
 * The chain order is the resolver's; a hook may force a target the resolver skipped or veto the switch entirely, and
 * whatever it leaves behind is what the step runs on next. Nothing here waits: a switch is immediate, unlike a retry.
 */
const failover = (input: {
  readonly policy: RecoverySchema.ResolvedPolicy
  readonly current: RecoverySchema.Target
  readonly failure: RecoverySchema.ClassifiedFailure
  readonly requirement: RecoveryFallback.Requirement | undefined
  readonly online: boolean
  readonly sessionID: SessionSchema.ID
  readonly step: number | undefined
  readonly hooks: Option.Option<PluginHooks.Interface>
  readonly capabilities: (target: RecoverySchema.Target) => Effect.Effect<RecoveryFallback.ModelCapability | undefined>
  readonly allow: (targetKey: string) => Effect.Effect<boolean>
  readonly visited: Array<RecoverySchema.Target>
}) =>
  Effect.gen(function* () {
    // A human has to intervene; moving the step to a model that will refuse it the same way only hides that.
    if (input.failure.action === "await_user" || input.requirement === undefined) return undefined
    const candidates = yield* RecoveryFallback.candidates({
      policy: input.policy,
      current: input.current,
      visited: input.visited,
      requirement: input.requirement,
      networkOnline: input.online,
      capabilities: input.capabilities,
      allow: input.allow,
    })
    const event: RecoveryBeforeFallback = {
      sessionID: input.sessionID,
      stepID: input.step === undefined ? "" : String(input.step),
      from: input.current,
      candidates,
    }
    if (Option.isSome(input.hooks))
      yield* input.hooks.value
        .trigger("recovery", "beforeFallback", event)
        .pipe(Effect.ignoreCause({ log: "Warn", message: "A recovery beforeFallback hook failed" }))
    if (event.allow === false) return undefined
    const chosen = event.chosen ?? candidates.find((candidate) => candidate.skipped === undefined)?.target
    if (chosen === undefined) return undefined
    input.visited.push(input.current)
    return chosen
  })

/**
 * Answers for a target whose capabilities are not known yet — the runner resolves it from the catalog and says what it
 * can do. What it says is remembered, so the next decision (and `/api/recovery/health`) reads it without resolving.
 */
export type Learn = (target: RecoverySchema.Target) => Effect.Effect<RecoveryFallback.ModelCapability | undefined>

export const policy = (
  sessionID: SessionSchema.ID,
  observe: Observe = () => Effect.void,
  learn?: Learn,
  /** Targets an earlier process already left behind, so a resumed step does not walk back into one. */
  resumed: ReadonlyArray<RecoverySchema.Target> = [],
) =>
  Effect.gen(function* () {
    const decide = yield* ModelRetry.policy
    // WideCode: the hardcoded retry allowance is only the fallback. When the recovery engine is in the graph, its policy
    // owns the per-class attempt ceiling, and a device that is offline pauses the loop instead of burning attempts.
    const recovery = yield* Effect.serviceOption(RecoveryPolicyState.Service)
    const network = yield* Effect.serviceOption(RecoveryNetwork.Service)
    const hooks = yield* Effect.serviceOption(PluginHooks.Service)
    const health = yield* Effect.serviceOption(RecoveryHealth.Service)
    const auth = yield* Effect.serviceOption(RecoveryAuth.Service)
    // Targets this step has already left behind; a step never ping-pongs back to one it gave up on.
    const visited: Array<RecoverySchema.Target> = [...resumed]
    const store = yield* Effect.serviceOption(RecoveryStore.Service)
    // The first target this policy ever saw is the step's original, and the one a resume returns to.
    let original: RecoverySchema.Target | undefined
    // Attempts are budgeted per target, so a step that moves on gets that target's fresh allowance rather than
    // inheriting the number of attempts the previous one burned.
    const perTarget = new Map<string, number>()
    /** Writes the step's place in recovery, so an Android kill cannot lose which target it moved to. */
    const remember = (
      target: RecoverySchema.Target,
      patch: Partial<RecoverySchema.SessionState> & { readonly phase: RecoverySchema.Phase },
      attempt: number,
    ) =>
      Option.isSome(store)
        ? Effect.gen(function* () {
            const existing = yield* store.value.getSession(sessionID)
            yield* store.value.putSession({
              sessionID,
              stepID: existing?.stepID ?? "",
              originalModelRef: original ?? target,
              activeModelRef: target,
              attempt,
              visitedTargets: [...visited],
              updatedAtMs: yield* Clock.currentTimeMillis,
              ...(existing?.nextWakeAtMs === undefined ? {} : { nextWakeAtMs: existing.nextWakeAtMs }),
              ...patch,
            })
          })
        : Effect.void

    return (input: Input) =>
      Effect.gen(function* () {
        const next = yield* decide(input)
        const engine = Option.isSome(recovery) ? recovery.value : undefined
        const settings = engine === undefined ? undefined : yield* engine.get
        const enabled = settings?.enabled === true
        const target: RecoverySchema.Target = {
          providerID: input.model.providerID,
          modelID: input.model.id,
        }
        original ??= target
        const online = Option.isSome(network) ? yield* network.value.online : true
        // Classifying before the provider's own retry policy is consulted matters: an auth failure is not transient, so
        // that policy has nothing to retry, yet renewing the grant is exactly what fixes it.
        const classified =
          enabled && settings !== undefined
            ? yield* consult(hooks, {
                sessionID,
                target,
                message: input.cause.reason?.message ?? String(input.cause),
                ...(input.cause.reason?.http?.status === undefined ? {} : { status: input.cause.reason.http.status }),
                classified: RecoveryClassifier.classify({
                  cause: input.cause,
                  context: { networkOnline: online, credentialRefreshable: input.credentialRefreshable === true },
                  target,
                }),
              })
            : undefined

        // A credential the engine can renew is renewed once, then the step tries the same target again; that attempt
        // repairs the failure instead of retrying it, so it does not spend the target's budget.
        if (
          enabled &&
          classified?.failureClass === "AUTH_RECOVERABLE" &&
          input.refreshCredential !== undefined
        ) {
          const attempt = next?.attempt ?? 1
          yield* remember(target, { phase: "AUTH_REFRESH" }, attempt)
          const renewed = yield* renew(
            auth,
            input.connectionID ?? RecoverySchema.targetKey(target),
            input.refreshCredential,
          )
          if (renewed) return { retry: true as const, attempt, delay: 0 }
          // Nothing renewed it: only a human reconnecting the integration can help now.
          const terminal = { ...classified, failureClass: "AUTH_TERMINAL" as const }
          yield* remember(target, { phase: "PAUSED_NEEDS_USER", lastError: terminal }, attempt)
          yield* observe({
            failureClass: "AUTH_TERMINAL",
            message: classified.message,
            attempt,
            kind: "auth_required",
          })
          return { retry: false as const }
        }

        if (!next) return { retry: false as const }

        if (engine !== undefined && settings?.enabled === true && classified !== undefined) {
          // Narrowed once, so the capability lookup below closes over a defined engine.
          const recovering = engine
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
          const spent = (perTarget.get(RecoverySchema.targetKey(target)) ?? 0) + 1
          perTarget.set(RecoverySchema.targetKey(target), spent)
          if (spent >= attemptsBudget(settings, classified.failureClass)) {
            // This target is spent, but another authorized one may still serve the step.
            const switched = yield* failover({
              policy: settings,
              current: target,
              failure: classified,
              requirement: input.requirement,
              online,
              sessionID,
              step: input.step,
              hooks,
              capabilities: (target) =>
                Effect.gen(function* () {
                  const known = yield* recovering.capabilitiesFor(target)
                  if (known !== undefined || learn === undefined) return known
                  const described = yield* learn(target).pipe(Effect.orElseSucceed(() => undefined))
                  // Remember it: the resolver runs again on every decision, and the API reports the same record.
                  if (described !== undefined) yield* recovering.registerCapabilities(target, described)
                  return described
                }),
              allow: Option.isSome(health) ? health.value.allow : () => Effect.succeed(true),
              visited,
            })
            if (switched !== undefined) {
              yield* remember(switched, { phase: "SWITCHING_TARGET" }, next.attempt)
              yield* observe({ ...observation, kind: "model_switched", from: target, target: switched })
              return { retry: true as const, attempt: next.attempt, delay: 0, switchTo: switched }
            }
            const terminal =
              classified.failureClass === "AUTH_TERMINAL" || classified.failureClass === "BILLING_OR_HARD_QUOTA"
            // A step that ended for a human or for good leaves that behind for the boot reconciler to read.
            yield* remember(
              target,
              { phase: terminal ? "PAUSED_NEEDS_USER" : "EXHAUSTED", lastError: classified },
              next.attempt,
            )
            yield* observe({ ...observation, kind: terminal ? "auth_required" : "exhausted" })
            return { retry: false as const }
          }
          if (next.retry) {
            const now = yield* Clock.currentTimeMillis
            yield* observe({ ...observation, kind: "retry_scheduled", wakeAtMs: now + next.delay })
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

export const make = (
  bus: Bus.Interface,
  sessionID: SessionSchema.ID,
  learn?: Learn,
  resumed: ReadonlyArray<RecoverySchema.Target> = [],
) =>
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
        if (observation.kind === "model_switched")
          return yield* bus.publish(RecoverySchema.Event.ModelSwitched, {
            sessionID,
            failureClass: observation.failureClass,
            message: observation.message,
            attempt: observation.attempt,
            ...(observation.from === undefined ? {} : { from: observation.from }),
            ...(observation.target === undefined ? {} : { target: observation.target }),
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
    const decide = yield* policy(sessionID, observe, learn, resumed)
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
    // The step finished (or the turn ended it): nothing is left for a restart to resume.
    const settle: Effect.Effect<void> = Effect.gen(function* () {
      const store = yield* Effect.serviceOption(RecoveryStore.Service)
      if (Option.isSome(store)) yield* store.value.deleteSession(sessionID)
    })
    return { decide, wait, settle }
  })
