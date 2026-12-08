import { describe, expect } from "bun:test"
import { Duration, Effect, Layer, Ref } from "effect"
import {
  AIError,
  AuthenticationError,
  InvalidRequestError,
  ProviderInternalError,
  QuotaExceededError,
  RateLimitError,
} from "@opencode/ai/effect"
import { ConfigRecovery } from "@opencode/schema/config/recovery"
import { Recovery } from "@opencode/schema/recovery"
import { RecoveryAuth } from "../../src/recovery/auth-recovery.js"
import { RecoveryHealth } from "../../src/recovery/health.js"
import { RecoveryNetwork } from "../../src/recovery/network.js"
import { RecoveryOrchestrator } from "../../src/recovery/orchestrator.js"
import { RecoveryPolicyState } from "../../src/recovery/policy.js"
import { RecoveryStore } from "../../src/recovery/store.js"
import { it } from "../lib/effect.js"

const claude = (modelID = "claude"): Recovery.Target => ({ providerID: "anthropic", modelID })
const gemini: Recovery.Target = { providerID: "google", modelID: "gemini" }
const local: Recovery.Target = { providerID: "ollama", modelID: "llama3" }

const requirement = { tools: true, modalities: ["text"] as RecoveryFallbackModality[], estimatedPromptTokens: 1_000 }
type RecoveryFallbackModality = "text" | "image" | "pdf" | "audio" | "video"

const providerError = (reason: unknown) => new AIError({ reason: reason as never })

interface Harness {
  readonly layer: Layer.Layer<
    | RecoveryOrchestrator.Service
    | RecoveryStore.Service
    | RecoveryHealth.Service
    | RecoveryAuth.Service
    | RecoveryNetwork.Service
    | RecoveryPolicyState.Service
  >
}

/**
 * Builds the whole recovery graph over an in-memory store, with an instant sleep so a test never waits for a backoff.
 * `policy` is resolved exactly like the config block, and every listed target is described as capable and local-friendly
 * unless the test overrides it.
 */
const harness = (input: {
  readonly policy?: Recovery.Policy
  readonly capabilities?: ReadonlyArray<{ target: Recovery.Target; local?: boolean }>
  readonly online?: boolean
  readonly emit?: (type: string, data: Record<string, unknown>) => void
} = {}): Harness => {
  const store = RecoveryStore.memory()
  const health = RecoveryHealth.layer().pipe(Layer.provide(store))
  const policy = RecoveryPolicyState.layer(input.policy)
  const network = RecoveryNetwork.layer({ online: input.online ?? true, metered: false })
  const auth = RecoveryAuth.layer
  const orchestrator = RecoveryOrchestrator.layer({
    sleep: () => Effect.void,
    emit: (type, data) => Effect.sync(() => input.emit?.(type, data)),
  }).pipe(Layer.provide(Layer.mergeAll(store, health, policy, network, auth)))
  const registered = Effect.gen(function* () {
    const state = yield* RecoveryPolicyState.Service
    for (const entry of input.capabilities ?? []) {
      yield* state.registerCapabilities(entry.target, {
        tools: true,
        modalities: ["text", "image", "pdf"],
        contextLimit: 200_000,
        local: entry.local ?? false,
      })
    }
  })
  const seeded = Layer.effectDiscard(registered).pipe(Layer.provide(policy))
  return { layer: Layer.mergeAll(orchestrator, seeded, store, health, policy, network, auth) }
}

describe("recovery orchestrator", () => {
  it.effect("fails a spent quota window over to the next authorized target instead of retrying it", () => {
    const policy: Recovery.Policy = {
      fallbackChains: { "anthropic/*": [{ providerID: "google", modelID: "gemini" }] },
    }
    const { layer } = harness({ policy, capabilities: [{ target: gemini }] })
    return Effect.gen(function* () {
      const orchestrator = yield* RecoveryOrchestrator.Service
      const seen = yield* Ref.make<Array<string>>([])
      const result = yield* orchestrator.execute(
        {
          sessionID: "ses_1",
          stepID: "step_1",
          target: claude(),
          requirement,
          credentialRefreshable: false,
        },
        (input) =>
          Effect.gen(function* () {
            yield* Ref.update(seen, (current) => [...current, Recovery.targetKey(input.target)])
            if (input.target.providerID === "anthropic")
              return yield* Effect.fail(
                providerError(new QuotaExceededError({ message: "Weekly limit", limitWindow: "weekly" })),
              )
            return "ok"
          }),
      )
      expect(result).toBe("ok")
      expect(yield* Ref.get(seen)).toEqual(["anthropic/claude:", "google/gemini:"])
      const state = yield* orchestrator.state("ses_1")
      // A resolved step leaves nothing behind for the boot reconciler.
      expect(state).toBeUndefined()
    }).pipe(Effect.provide(layer))
  })

  it.effect("stops at maxAttemptsPerTarget for a burst throttle and reports exhaustion", () => {
    const { layer } = harness({ policy: { maxAttemptsPerTarget: { rateLimit: 3 } } })
    return Effect.gen(function* () {
      const orchestrator = yield* RecoveryOrchestrator.Service
      const attempts = yield* Ref.make(0)
      const exit = yield* orchestrator
        .execute(
          { sessionID: "ses_2", stepID: "step_2", target: claude(), requirement, credentialRefreshable: false },
          () =>
            Effect.gen(function* () {
              yield* Ref.update(attempts, (n) => n + 1)
              return yield* Effect.fail(providerError(new RateLimitError({ message: "slow down", retryAfterMs: 10 })))
            }),
        )
        .pipe(Effect.exit)
      expect(exit._tag).toBe("Failure")
      expect(yield* Ref.get(attempts)).toBe(3)
      const state = yield* orchestrator.state("ses_2")
      expect(state?.phase).toBe("EXHAUSTED")
    }).pipe(Effect.provide(layer))
  })

  it.effect("a zero step budget disables retries entirely", () => {
    const { layer } = harness({ policy: { maxElapsedMsPerStep: 0 } })
    return Effect.gen(function* () {
      const orchestrator = yield* RecoveryOrchestrator.Service
      const attempts = yield* Ref.make(0)
      const exit = yield* orchestrator
        .execute(
          { sessionID: "ses_3", stepID: "step_3", target: claude(), requirement, credentialRefreshable: false },
          () =>
            Effect.gen(function* () {
              yield* Ref.update(attempts, (n) => n + 1)
              return yield* Effect.fail(providerError(new ProviderInternalError({ message: "503" })))
            }),
        )
        .pipe(Effect.exit)
      expect(exit._tag).toBe("Failure")
      expect(yield* Ref.get(attempts)).toBe(1)
    }).pipe(Effect.provide(layer))
  })

  it.effect("forwards every decision to a sink attached after the layer was built", () => {
    // The server builds this service from the node graph, where the bus does not exist yet; the sink arrives later.
    const { layer } = harness({ policy: { maxAttemptsPerTarget: { rateLimit: 2 } } })
    return Effect.gen(function* () {
      const orchestrator = yield* RecoveryOrchestrator.Service
      const events = yield* Ref.make<Array<[string, Record<string, unknown>]>>([])
      yield* orchestrator.setEmit((type, data) => Ref.update(events, (current) => [...current, [type, data]]))
      const exit = yield* orchestrator
        .execute(
          { sessionID: "ses_emit", stepID: "step_emit", target: claude(), requirement, credentialRefreshable: false },
          () => Effect.fail(providerError(new RateLimitError({ message: "slow down", retryAfterMs: 10 }))),
        )
        .pipe(Effect.exit)
      expect(exit._tag).toBe("Failure")
      const seen = yield* Ref.get(events)
      const types = seen.map(([type]) => type)
      // The budget counts attempts, so a ceiling of two means one retry; each emission is what the phone renders.
      expect(types).toEqual(["retry_scheduled", "exhausted"])
      expect(seen[0][1].sessionID).toBe("ses_emit")
      expect(typeof seen[0][1].wakeAtMs).toBe("number")
      expect(seen[1][1].failureClass).toBe("RATE_LIMIT_TRANSIENT")
    }).pipe(Effect.provide(layer))
  })

  it.effect("discards a partial attempt before retrying, and never replays a completed tool call", () => {
    const { layer } = harness({ policy: { maxAttemptsPerTarget: { outage: 2 } } })
    return Effect.gen(function* () {
      const orchestrator = yield* RecoveryOrchestrator.Service
      const store = yield* RecoveryStore.Service
      const attemptIDs = yield* Ref.make<Array<string>>([])
      let attemptCount = 0
      yield* orchestrator.execute(
        { sessionID: "ses_4", stepID: "step_4", target: claude(), requirement, credentialRefreshable: false },
        (input) =>
          Effect.gen(function* () {
            yield* Ref.update(attemptIDs, (current) => [...current, input.attemptID])
            attemptCount += 1
            if (attemptCount === 1) {
              // The first attempt streams a little text and then the socket dies before any tool runs.
              return yield* Effect.fail(providerError(new ProviderInternalError({ message: "stream reset" })))
            }
            return "ok"
          }),
      )
      const ids = yield* Ref.get(attemptIDs)
      expect(ids).toHaveLength(2)
      expect(ids[0]).not.toBe(ids[1])
      // The failed attempt is durable and marked discarded, so its partial text is excluded from replay.
      expect(yield* store.discardedAttempts({ sessionID: "ses_4", stepID: "step_4" })).toEqual([ids[0]])

      // A tool that already completed is never run again.
      expect(yield* orchestrator.toolCompleted({ sessionID: "ses_4", stepID: "step_4", toolCallID: "call_1" })).toBe(
        false,
      )
      yield* orchestrator.recordToolCompletion({ sessionID: "ses_4", stepID: "step_4", toolCallID: "call_1" })
      expect(yield* orchestrator.toolCompleted({ sessionID: "ses_4", stepID: "step_4", toolCallID: "call_1" })).toBe(
        true,
      )
    }).pipe(Effect.provide(layer))
  })

  it.effect("caps compaction at two retries and then fails over to a larger-context model", () => {
    const policy: Recovery.Policy = {
      fallbackChains: { "*": [{ providerID: "google", modelID: "gemini" }] },
    }
    const { layer } = harness({ policy, capabilities: [{ target: gemini }] })
    return Effect.gen(function* () {
      const orchestrator = yield* RecoveryOrchestrator.Service
      const compactions = yield* Ref.make(0)
      yield* orchestrator.execute(
        {
          sessionID: "ses_5",
          stepID: "step_5",
          target: claude(),
          requirement,
          credentialRefreshable: false,
          // Compaction "succeeds" every time, but the model still refuses the prompt.
          compact: Effect.map(Ref.updateAndGet(compactions, (n) => n + 1), () => 1_000),
        },
        (input) =>
          input.target.providerID === "google"
            ? Effect.succeed("ok")
            : Effect.fail(providerError(new InvalidRequestError({ message: "context_length_exceeded", classification: "context-overflow" }))),
      )
      expect(yield* Ref.get(compactions)).toBe(2)
    }).pipe(Effect.provide(layer))
  })

  it.effect("compacts pre-flight when the prompt cannot fit the target's window (#46164)", () => {
    // The target only has a 1k window and the prompt claims 5k, so no model call may be spent before compaction.
    const { layer } = harness({ capabilities: [{ target: claude() }] })
    return Effect.gen(function* () {
      const orchestrator = yield* RecoveryOrchestrator.Service
      const state = yield* RecoveryPolicyState.Service
      yield* state.registerCapabilities(claude(), {
        tools: true,
        modalities: ["text"],
        contextLimit: 1_000,
        local: false,
      })
      const calls = yield* Ref.make(0)
      const compactions = yield* Ref.make(0)
      const result = yield* orchestrator.execute(
        {
          sessionID: "ses_pre",
          stepID: "step_pre",
          target: claude(),
          requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 5_000 },
          credentialRefreshable: false,
          compact: Effect.map(Ref.updateAndGet(compactions, (n) => n + 1), () => 500),
        },
        () => Effect.map(Ref.updateAndGet(calls, (n) => n + 1), () => "ok"),
      )
      expect(result).toBe("ok")
      // Exactly two model calls: the pre-flight compaction, then the real one. The 5k attempt never happened first.
      expect(yield* Ref.get(compactions)).toBe(1)
      expect(yield* Ref.get(calls)).toBe(1)
    }).pipe(Effect.provide(layer))
  })

  it.effect("pauses instead of spending attempts while the device is offline, then resumes on reconnect", () => {
    const { layer } = harness({ online: false })
    return Effect.gen(function* () {
      const orchestrator = yield* RecoveryOrchestrator.Service
      const network = yield* RecoveryNetwork.Service
      const attempts = yield* Ref.make(0)
      // Come back online shortly after the step parks itself.
      yield* Effect.forkChild(
        Effect.gen(function* () {
          yield* Effect.yieldNow
          yield* Effect.yieldNow
          yield* network.set({ online: true })
        }),
        { startImmediately: true },
      )
      const result = yield* orchestrator.execute(
        { sessionID: "ses_6", stepID: "step_6", target: claude(), requirement, credentialRefreshable: false },
        () =>
          Effect.gen(function* () {
            const count = yield* Ref.updateAndGet(attempts, (n) => n + 1)
            if (count === 1)
              return yield* Effect.fail(
                providerError(new ProviderInternalError({ message: "no route to host" })),
              )
            return "ok"
          }),
      )
      expect(result).toBe("ok")
      expect(yield* Ref.get(attempts)).toBe(2)
    }).pipe(Effect.provide(layer))
  })
})

describe("single-flight auth recovery", () => {
  it.effect("five concurrent subagents produce exactly one credential refresh", () =>
    Effect.gen(function* () {
      const auth = yield* RecoveryAuth.Service
      const runs = yield* Ref.make(0)
      const refresh = Effect.gen(function* () {
        yield* Ref.update(runs, (n) => n + 1)
        // Hold the flight open so the other four callers join it instead of starting their own.
        yield* Effect.yieldNow
        yield* Effect.yieldNow
        yield* Effect.yieldNow
      })
      const outcomes = yield* Effect.forEach(
        Array.from({ length: 5 }, (_, index) => index),
        () => auth.run("conn_1", refresh),
        { concurrency: "unbounded" },
      )
      expect(yield* Ref.get(runs)).toBe(1)
      expect(outcomes.every((outcome) => outcome.exit._tag === "Success")).toBe(true)
      const counts = yield* auth.executions
      expect(counts.get("conn_1")).toBe(1)
    }).pipe(Effect.provide(RecoveryAuth.layer)),
  )

  it.effect("refreshes again after the flight settles", () =>
    Effect.gen(function* () {
      const auth = yield* RecoveryAuth.Service
      const runs = yield* Ref.make(0)
      const refresh = Ref.update(runs, (n) => n + 1)
      yield* auth.run("conn_2", refresh)
      yield* auth.run("conn_2", refresh)
      expect(yield* Ref.get(runs)).toBe(2)
      expect(yield* auth.inFlight).toBe(0)
    }).pipe(Effect.provide(RecoveryAuth.layer)),
  )

  it.effect("a 401 refresh failure is shared with every waiter, not retried five times", () =>
    Effect.gen(function* () {
      const auth = yield* RecoveryAuth.Service
      const runs = yield* Ref.make(0)
      const refresh = Effect.gen(function* () {
        yield* Ref.update(runs, (n) => n + 1)
        yield* Effect.yieldNow
        yield* Effect.yieldNow
        yield* Effect.yieldNow
        return yield* Effect.fail(new AuthenticationError({ message: "invalid_grant" }))
      })
      const outcomes = yield* Effect.forEach([1, 2, 3, 4, 5], () => auth.run("conn_3", refresh), {
        concurrency: "unbounded",
      })
      expect(yield* Ref.get(runs)).toBe(1)
      expect(outcomes.every((outcome) => outcome.exit._tag === "Failure")).toBe(true)
    }).pipe(Effect.provide(RecoveryAuth.layer)),
  )
})

describe("provider health registry", () => {
  it.effect("opens the circuit after the threshold and cools the target down", () =>
    Effect.gen(function* () {
      const health = yield* RecoveryHealth.Service
      const failure: Recovery.ClassifiedFailure = {
        failureClass: "PROVIDER_OUTAGE",
        action: "failover",
        message: "529 overloaded",
      }
      for (let index = 0; index < 3; index++) yield* health.recordFailure({ target: claude(), failure })
      const snapshot = yield* health.snapshot(Recovery.targetKey(claude()))
      expect(snapshot?.circuitState).toBe("OPEN")
      expect(snapshot?.consecutiveFailures).toBe(3)
      expect(snapshot?.cooldownUntilMs).toBeDefined()
      expect(yield* health.allow(Recovery.targetKey(claude()))).toBe(false)
      expect(yield* health.cooldownRemaining(Recovery.targetKey(claude()))).toBeGreaterThan(0)
    }).pipe(Effect.provide(RecoveryHealth.layer().pipe(Layer.provide(RecoveryStore.memory())))),
  )

  it.effect("persists a quota cooldown from the window's reset time and clears it on reset", () =>
    Effect.gen(function* () {
      const health = yield* RecoveryHealth.Service
      const resetAtMs = Date.now() + 3_600_000
      yield* health.recordFailure({
        target: claude(),
        failure: {
          failureClass: "QUOTA_WINDOW_EXHAUSTED",
          action: "failover",
          message: "weekly limit",
          limitWindow: "weekly",
          resetAtMs,
        },
      })
      const snapshot = yield* health.snapshot(Recovery.targetKey(claude()))
      expect(snapshot?.circuitState).toBe("OPEN")
      expect(snapshot?.cooldownUntilMs).toBe(resetAtMs)
      yield* health.reset()
      expect(yield* health.snapshot(Recovery.targetKey(claude()))).toBeUndefined()
    }).pipe(Effect.provide(RecoveryHealth.layer().pipe(Layer.provide(RecoveryStore.memory())))),
  )

  it.effect("a success closes the circuit and clears the failure count", () =>
    Effect.gen(function* () {
      const health = yield* RecoveryHealth.Service
      yield* health.recordFailure({
        target: claude(),
        failure: { failureClass: "PROVIDER_OUTAGE", action: "failover", message: "503" },
      })
      yield* health.recordSuccess(claude())
      const snapshot = yield* health.snapshot(Recovery.targetKey(claude()))
      expect(snapshot).toMatchObject({ circuitState: "CLOSED", consecutiveFailures: 0 })
    }).pipe(Effect.provide(RecoveryHealth.layer().pipe(Layer.provide(RecoveryStore.memory())))),
  )
})
