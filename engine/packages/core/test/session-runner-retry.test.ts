import { describe, expect, test } from "bun:test"
import {
  AIError,
  AuthenticationError,
  HttpContext,
  InvalidRequestError,
  ProviderInternalError,
  RateLimitError,
  TransportError,
} from "@opencode/ai/effect"
import { ModelRetry } from "@opencode/core/model-retry"
import { Agent } from "@opencode/schema/agent"
import { Model } from "@opencode/schema/model"
import { Provider } from "@opencode/core/provider"
import { SessionSchema } from "@opencode/core/session/schema"
import { PluginHooks } from "@opencode/core/plugin/hooks"
import { RecoveryAuth, RecoveryHealth, RecoveryPolicyState, RecoveryStore } from "@opencode/core/recovery"
import { Recovery as RecoverySchema } from "@opencode/schema/recovery"
import { SessionRunnerRetry } from "@opencode/core/session/runner/retry"
import { toSessionError } from "@opencode/core/session/to-session-error"
import { Clock, Duration, Effect, Layer, Ref } from "effect"
import { LayerNode } from "@opencode/util/effect/layer-node"
import { TestClock } from "effect/testing"
import { it } from "./lib/effect"

const timeout = new AIError({
  reason: new TransportError({ message: "Timed out", transport: "http", operation: "request", code: "Timeout" }),
})
const internal = new AIError({ reason: new ProviderInternalError({ message: "internal" }) })
const dnsFailure = new AIError({
  reason: new TransportError({
    message: "getaddrinfo ENOTFOUND opencode.ai",
    transport: "http",
    operation: "request",
    code: "ENOTFOUND",
    url: "https://opencode.ai/zen/v1/responses",
  }),
})
const invalid = new AIError({
  reason: new InvalidRequestError({ message: "bad tool schema", http: new HttpContext({ url: "https://x", status: 400, headers: {} }) }),
})

const unauthorized = new AIError({
  reason: new AuthenticationError({
    message: "token expired",
    http: new HttpContext({ url: "https://x", status: 401, headers: {} }),
  }),
})
const refused = new AIError({
  reason: new TransportError({
    message: "Unable to connect",
    transport: "http",
    operation: "request",
    code: "ECONNREFUSED",
  }),
})

// `retry` is what the provider policy proposes. `false` is the state recovery acts on: that policy is done with this
// target, and the step would fail if nothing else could serve it.
const input = (cause: AIError, retry = cause.isRetryable) => ({
  cause,
  error: toSessionError(cause),
  agent: Agent.ID.make("build"),
  model: Model.Ref.make({ id: Model.ID.make("model"), providerID: Provider.ID.make("provider") }),
  hook: () => Effect.void,
  retry,
})

// Decisions for `count` consecutive failures of the same cause within one step.
const decisions = (cause: AIError, count: number) =>
  Effect.gen(function* () {
    const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_retry"))
    const results: boolean[] = []
    for (let i = 0; i < count; i++) results.push((yield* policy(input(cause))).retry)
    return results
  })

describe("SessionRunnerRetry.policy", () => {
  // The app renders what the runner decides: a retry it can count down, and the exhaustion that ends it.
  it.effect("names the class that ended a spent step in the event the phone renders", () =>
    Effect.gen(function* () {
      const seen: SessionRunnerRetry.Observation[] = []
      const observe = (observation: SessionRunnerRetry.Observation) => Effect.sync(() => void seen.push(observation))
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_observe"), observe)

      // The provider policy is done with this target and the step has no other target to go to.
      const decision = yield* policy(input(internal, false))

      expect(decision.retry).toBe(false)
      expect(seen.map((observation) => observation.kind)).toEqual(["exhausted"])
      expect(seen[0].failureClass).toBe("PROVIDER_OUTAGE")
      expect(seen[0].message).toBe("internal")
    }).pipe(Effect.provide(RecoveryPolicyState.layer())),
  )

  it.effect("lets a plugin replace the verdict, and the event follows it", () =>
    Effect.gen(function* () {
      const hooks = yield* PluginHooks.Service
      const seen: SessionRunnerRetry.Observation[] = []
      const consulted: Array<{ sessionID?: string; target?: unknown; failureClass?: string }> = []
      yield* hooks.register("recovery", "classify", (event) =>
        Effect.sync(() => {
          consulted.push({ sessionID: event.sessionID, target: event.target, failureClass: event.classified.failureClass })
          // This plugin knows the provider's 500 wording: the credential is the problem, not the service.
          if (event.classified.failureClass === "PROVIDER_OUTAGE")
            event.classified = { ...event.classified, failureClass: "AUTH_TERMINAL", action: "await_user" }
        }),
      )

      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_hook"), (observation) =>
        Effect.sync(() => void seen.push(observation)),
      )
      const decision = yield* policy(input(internal, false))

      // The step still ends, but on the class the plugin named — the app shows a sign-in, not a provider outage.
      expect(decision.retry).toBe(false)
      expect(seen.map((observation) => observation.kind)).toEqual(["auth_required"])
      expect(seen[0].failureClass).toBe("AUTH_TERMINAL")
      expect(consulted[0]).toEqual({
        sessionID: "ses_hook",
        target: { providerID: "provider", modelID: "model" },
        failureClass: "PROVIDER_OUTAGE",
      })
    }).pipe(Effect.provide(Layer.merge(RecoveryPolicyState.layer(), LayerNode.compile(PluginHooks.node)))),
  )

  it.effect("keeps the built-in verdict when a classify hook throws", () =>
    Effect.gen(function* () {
      const hooks = yield* PluginHooks.Service
      yield* hooks.register("recovery", "classify", () =>
        Effect.sync(() => {
          throw new Error("plugin bug")
        }),
      )

      const seen: SessionRunnerRetry.Observation[] = []
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_hook_throw"), (observation) =>
        Effect.sync(() => void seen.push(observation)),
      )
      const decision = yield* policy(input(internal, false))
      // A broken plugin does not change the verdict the engine reached on its own.
      expect(decision.retry).toBe(false)
      expect(seen[0].failureClass).toBe("PROVIDER_OUTAGE")
      expect(seen[0].kind).toBe("exhausted")
    }).pipe(Effect.provide(Layer.merge(RecoveryPolicyState.layer(), LayerNode.compile(PluginHooks.node)))),
  )

  it.effect("moves a spent step to the next authorized target instead of ending it", () =>
    Effect.gen(function* () {
      const seen: SessionRunnerRetry.Observation[] = []
      const gemini = { providerID: "google", modelID: "gemini" }
      // The runner answers for targets the policy has never seen, which is how a first failover becomes possible.
      const learned: Array<string> = []
      const policy = yield* SessionRunnerRetry.policy(
        SessionSchema.ID.make("ses_switch"),
        (observation) => Effect.sync(() => void seen.push(observation)),
        (target) =>
          Effect.sync(() => {
            learned.push(`${target.providerID}/${target.modelID}`)
            return { tools: true, modalities: ["text"] as const, contextLimit: 1_000_000, local: false }
          }),
      )
      const attempt = (): boolean => Effect.succeed(true)

      // The provider policy is done with this target, and another one in the chain can serve the step.
      const decisions: Array<SessionRunnerRetry.Decision | { retry: false }> = []
      for (let i = 0; i < 4 && attempt(); i++) {
        const decision = yield* policy({
          ...input(internal, false),
          requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
        })
        decisions.push(decision)
        if (!decision.retry) break
        if ("switchTo" in decision && decision.switchTo) break
      }

      const switched = decisions.find((decision) => decision.retry && "switchTo" in decision)
      expect(switched).toBeDefined()
      expect(switched?.retry && "switchTo" in switched ? switched.switchTo : undefined).toEqual(gemini)
      // A switch is immediate: no backoff to wait out.
      expect(switched?.retry ? switched.delay : undefined).toBe(0)
      // The step continues on the new target: it is a fresh decision, on a model that has not failed yet.
      const onGemini = yield* policy({
        ...input(internal, false),
        model: Model.Ref.make({ id: Model.ID.make("gemini"), providerID: Provider.ID.make("google") }),
        requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
      })
      expect(onGemini.retry).toBe(false)

      expect(learned).toContain("google/gemini")
      // Remembered, so the next decision and the health API read it instead of resolving the model again.
      const state = yield* RecoveryPolicyState.Service
      expect(yield* state.capabilitiesFor(gemini)).toEqual({
        tools: true,
        modalities: ["text"],
        contextLimit: 1_000_000,
        local: false,
      })
      const event = seen.find((observation) => observation.kind === "model_switched")
      expect(event?.from?.providerID).toBe("provider")
      expect(event?.target).toEqual(gemini)
      expect(event?.failureClass).toBe("PROVIDER_OUTAGE")
    }).pipe(
      Effect.provide(
        Layer.merge(
          RecoveryPolicyState.layer({
            fallbackChains: { "provider/model": [{ providerID: "google", modelID: "gemini" }] },
          }),
          LayerNode.compile(PluginHooks.node),
        ),
      ),
    ),
  )

  it.effect("switches now instead of holding the step for a long provider wait", () =>
    Effect.gen(function* () {
      const gemini = { providerID: "google", modelID: "gemini" }
      const policy = yield* SessionRunnerRetry.policy(
        SessionSchema.ID.make("ses_impatient"),
        () => Effect.void,
        () => Effect.succeed({ tools: true, modalities: ["text"] as const, contextLimit: 1_000_000, local: false }),
      )

      // The provider asks for nearly two minutes before it will answer again, and another authorized target is ready
      // right now: holding the session for the wait is time the user watches a spinner for nothing.
      const throttled = new AIError({ reason: new RateLimitError({ message: "Wait", retryAfterMs: 110_000 }) })
      const decision = yield* policy({
        ...input(throttled),
        requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
      })

      expect(decision.retry).toBe(true)
      expect(decision.retry && "switchTo" in decision ? decision.switchTo : undefined).toEqual(gemini)
      // A switch is immediate: the wait the provider asked for is not inherited by the new target.
      expect(decision.retry ? decision.delay : undefined).toBe(0)
    }).pipe(
      Effect.provide(
        Layer.merge(
          RecoveryStore.memory(),
          RecoveryPolicyState.layer({ fallbackChains: { "provider/model": [{ providerID: "google", modelID: "gemini" }] } }),
        ),
      ),
    ),
  )

  it.effect("asks the runner to keep the model it switched to when the policy pins the fallback", () =>
    Effect.gen(function* () {
      const policy = yield* SessionRunnerRetry.policy(
        SessionSchema.ID.make("ses_pin"),
        () => Effect.void,
        () => Effect.succeed({ tools: true, modalities: ["text"] as const, contextLimit: 1_000_000, local: false }),
      )

      const decision = yield* policy({
        ...input(internal, false),
        requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
      })

      expect(decision.retry).toBe(true)
      expect("switchTo" in decision && decision.switchTo).toEqual({ providerID: "google", modelID: "gemini" })
      // Pinned: the session itself moves, so the next turn starts on the target that answered instead of retrying a
      // model this step already gave up on.
      expect(decision.retry && decision.pin).toBe(true)
    }).pipe(
      Effect.provide(
        Layer.merge(
          RecoveryStore.memory(),
          RecoveryPolicyState.layer({
            pinFallbackForSession: true,
            fallbackChains: { "provider/model": [{ providerID: "google", modelID: "gemini" }] },
          }),
        ),
      ),
    ),
  )

  it.effect("writes the step's place in recovery so a kill cannot lose the target it moved to", () =>
    Effect.gen(function* () {
      const store = yield* RecoveryStore.Service
      const gemini = { providerID: "google", modelID: "gemini" }
      const policy = yield* SessionRunnerRetry.policy(
        SessionSchema.ID.make("ses_persist"),
        () => Effect.void,
        () => Effect.succeed({ tools: true, modalities: ["text"] as const, contextLimit: 1_000_000, local: false }),
      )
      const ask = (attempt: number) => policy({ ...input(internal, false), requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 } })
      // Spend the outage budget, then switch.
      for (let i = 0; i < 10; i++) {
        const decision = yield* ask(i)
        if (!decision.retry) break
        if ("switchTo" in decision && decision.switchTo) break
      }

      const state = yield* store.getSession("ses_persist")
      expect(state?.phase).toBe("SWITCHING_TARGET")
      expect(state?.activeModelRef).toEqual(gemini)
      // The target the step began on is kept, so a resolution can return to it.
      expect(state?.originalModelRef).toEqual({ providerID: "provider", modelID: "model" })
      expect(state?.visitedTargets).toEqual([{ providerID: "provider", modelID: "model" }])
    }).pipe(
      Effect.provide(
        Layer.mergeAll(
          RecoveryStore.memory(),
          RecoveryPolicyState.layer({
            fallbackChains: { "provider/model": [{ providerID: "google", modelID: "gemini" }] },
          }),
        ),
      ),
    ),
  )

  it.effect("never walks back into a target an earlier process left behind", () =>
    Effect.gen(function* () {
      const store = yield* RecoveryStore.Service
      // The resumed row says gemini was already tried and abandoned before the process died.
      yield* store.putSession({
        sessionID: "ses_resume",
        stepID: "1",
        originalModelRef: { providerID: "provider", modelID: "model" },
        activeModelRef: { providerID: "provider", modelID: "model" },
        phase: "SWITCHING_TARGET",
        attempt: 4,
        visitedTargets: [{ providerID: "google", modelID: "gemini" }],
        updatedAtMs: 0,
      })

      const resumed = (yield* store.getSession("ses_resume"))?.visitedTargets ?? []
      const policy = yield* SessionRunnerRetry.policy(
        SessionSchema.ID.make("ses_resume"),
        () => Effect.void,
        () => Effect.succeed({ tools: true, modalities: ["text"] as const, contextLimit: 1_000_000, local: false }),
        resumed,
      )
      const decisions: Array<SessionRunnerRetry.Decision | { retry: false }> = []
      for (let i = 0; i < 10; i++) {
        const decision = yield* policy({
          ...input(internal, false),
          requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
        })
        decisions.push(decision)
        if (!decision.retry) break
        if ("switchTo" in decision && decision.switchTo) break
      }

      // Nothing left to switch to, so the step ends instead of returning to the abandoned target.
      expect(decisions.some((decision) => decision.retry && "switchTo" in decision)).toBe(false)
      expect((yield* store.getSession("ses_resume"))?.phase).toBe("EXHAUSTED")
    }).pipe(
      Effect.provide(
        Layer.mergeAll(
          RecoveryStore.memory(),
          RecoveryPolicyState.layer({
            fallbackChains: { "provider/model": [{ providerID: "google", modelID: "gemini" }] },
          }),
        ),
      ),
    ),
  )

  it.effect("renews a renewable credential once, then tries the same target again", () =>
    Effect.gen(function* () {
      const seen: SessionRunnerRetry.Observation[] = []
      const renewals = yield* Ref.make(0)
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_auth"), (observation) =>
        Effect.sync(() => void seen.push(observation)),
      )
      // A 401 on an OAuth grant is recoverable; the refresh is the repair, not a retry.
      const decision = yield* policy({
        ...input(unauthorized),
        credentialRefreshable: true,
        connectionID: "cred_1",
        refreshCredential: Ref.update(renewals, (count) => count + 1).pipe(Effect.as(true)),
      })
      expect(decision).toEqual({ retry: true, attempt: 2, delay: 0 })
      expect(yield* Ref.get(renewals)).toBe(1)
      // A repair is not a retry: nothing was scheduled, so nothing is announced.
      expect(seen).toEqual([])
    }).pipe(Effect.provide(RecoveryPolicyState.layer())),
  )

  it.effect("asks a human when the credential cannot be renewed", () =>
    Effect.gen(function* () {
      const seen: SessionRunnerRetry.Observation[] = []
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_auth_fail"), (observation) =>
        Effect.sync(() => void seen.push(observation)),
      )
      const decision = yield* policy({
        ...input(unauthorized),
        credentialRefreshable: true,
        connectionID: "cred_2",
        refreshCredential: Effect.succeed(false),
      })
      expect(decision.retry).toBe(false)
      expect(seen.map((observation) => observation.kind)).toEqual(["auth_required"])
      expect(seen[0].failureClass).toBe("AUTH_TERMINAL")
    }).pipe(Effect.provide(RecoveryPolicyState.layer())),
  )

  it.effect("shares one renewal across concurrent steps on the same credential", () =>
    Effect.gen(function* () {
      const calls = yield* Ref.make(0)
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_auth_shared"))
      const ask = () =>
        policy({
          ...input(unauthorized),
          credentialRefreshable: true,
          connectionID: "cred_shared",
          // One yield point is enough to let the other four fibers reach the registry before the leader completes.
          // (`yieldNow` is a plain effect here, not a thunk.)
          refreshCredential: Effect.yieldNow.pipe(
            Effect.andThen(Ref.updateAndGet(calls, (count) => count + 1)),
            Effect.as(true),
          ),
        })
      // Five subagents landing on the same expired token at once.
      const decisions = yield* Effect.all([ask(), ask(), ask(), ask(), ask()], { concurrency: "unbounded" })
      expect(decisions.every((decision) => decision.retry)).toBe(true)
      expect(yield* Ref.get(calls)).toBe(1)
    }).pipe(Effect.provide(Layer.merge(RecoveryAuth.layer, RecoveryPolicyState.layer()))),
  )

  it.effect("does not start another hop once the step has spent its elapsed allowance", () =>
    Effect.gen(function* () {
      const seen: SessionRunnerRetry.Observation[] = []
      const policy = yield* SessionRunnerRetry.policy(
        SessionSchema.ID.make("ses_elapsed"),
        (observation) => Effect.sync(() => void seen.push(observation)),
        () => Effect.succeed({ tools: true, modalities: ["text"] as const, contextLimit: 1_000_000, local: false }),
      )
      // An exhausted elapsed allowance: the step ends here even though the chain has another target.
      const decision = yield* policy({
        ...input(internal, false),
        requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
      })

      expect(decision.retry).toBe(false)
      expect(seen.map((observation) => observation.kind)).toEqual(["exhausted"])
      expect(seen.some((observation) => observation.kind === "model_switched")).toBe(false)
    }).pipe(
      Effect.provide(
        Layer.merge(
          RecoveryPolicyState.layer({
            maxElapsedMsPerStep: 0,
            fallbackChains: { "provider/model": [{ providerID: "google", modelID: "gemini" }] },
          }),
          LayerNode.compile(PluginHooks.node),
        ),
      ),
    ),
  )

  it.effect("publishes a dead target to every other step through the shared breaker", () =>
    Effect.gen(function* () {
      const health = yield* RecoveryHealth.Service
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_health"))
      // Three outages in a row reach the breaker's threshold, so the next step skips this target instead of
      // re-proving it dead — the same verdict every parallel subagent reads.
      for (let i = 0; i < 3; i++) yield* policy(input(internal, false))

      const snapshot = yield* health.snapshot(RecoverySchema.targetKey({ providerID: "provider", modelID: "model" }))
      expect(snapshot).toMatchObject({ consecutiveFailures: 3, circuitState: "OPEN", lastFailureClass: "PROVIDER_OUTAGE" })
      expect(yield* health.allow(RecoverySchema.targetKey({ providerID: "provider", modelID: "model" }))).toBe(false)
    }).pipe(Effect.provide(Layer.merge(RecoveryPolicyState.layer(), Layer.provide(RecoveryHealth.layer(), RecoveryStore.memory())))),
  )

  it.effect("leaves the breaker closed for a failure that says nothing about the target", () =>
    Effect.gen(function* () {
      const health = yield* RecoveryHealth.Service
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_health_request"))
      // A rejected request is the same failure however many times it is sent, and it is not the provider's fault.
      yield* policy(input(invalid, false))
      expect(yield* health.snapshot(RecoverySchema.targetKey({ providerID: "provider", modelID: "model" }))).toBeUndefined()
    }).pipe(Effect.provide(Layer.merge(RecoveryPolicyState.layer(), Layer.provide(RecoveryHealth.layer(), RecoveryStore.memory())))),
  )

  it.effect("lets a plugin veto or force the fallback target", () =>
    Effect.gen(function* () {
      const hooks = yield* PluginHooks.Service
      const forced = { providerID: "local", modelID: "llama3" }
      const seen: SessionRunnerRetry.Observation[] = []
      let consulted = 0
      yield* hooks.register("recovery", "beforeFallback", (event) =>
        Effect.sync(() => {
          consulted++
          event.chosen = forced
        }),
      )

      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_force"), (observation) =>
        Effect.sync(() => void seen.push(observation)),
      )
      const decisions: Array<SessionRunnerRetry.Decision | { retry: false }> = []
      for (let i = 0; i < 4; i++) {
        const decision = yield* policy({
          ...input(internal, false),
          requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
        })
        decisions.push(decision)
        if (!decision.retry) break
        if ("switchTo" in decision && decision.switchTo) break
      }

      expect(consulted).toBeGreaterThan(0)
      const switched = decisions.find((decision) => decision.retry && "switchTo" in decision)
      expect(switched?.retry && "switchTo" in switched ? switched.switchTo : undefined).toEqual(forced)
      expect(seen.find((observation) => observation.kind === "model_switched")?.target).toEqual(forced)
    }).pipe(
      Effect.provide(
        Layer.merge(
          RecoveryPolicyState.layer({ fallbackChains: { "provider/model": [{ providerID: "google", modelID: "gemini" }] } }),
          LayerNode.compile(PluginHooks.node),
        ),
      ),
    ),
  )

  it.effect("stops retrying transport timeouts after three attempts", () =>
    Effect.gen(function* () {
      expect(yield* decisions(timeout, 4)).toEqual([true, true, true, false])
    }),
  )

  it.effect("keeps the general allowance for other transient failures", () =>
    Effect.gen(function* () {
      expect(yield* decisions(internal, 11)).toEqual([...Array(10).fill(true), false])
    }),
  )

  it.effect("keeps retrying an unreachable host for an hour with gaps of at most 30 seconds", () =>
    Effect.gen(function* () {
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_retry"))
      const started = yield* Clock.currentTimeMillis
      const delays: number[] = []
      while (true) {
        const decision = yield* policy(input(dnsFailure))
        if (!decision.retry) break
        delays.push(decision.delay)
        yield* TestClock.adjust(Duration.millis(decision.delay))
      }
      const waited = (yield* Clock.currentTimeMillis) - started
      expect(delays.length).toBeGreaterThan(100)
      expect(Math.max(...delays)).toBeLessThanOrEqual(30_000)
      expect(waited).toBeGreaterThanOrEqual(Duration.toMillis(ModelRetry.UNREACHABLE_WINDOW))
      expect(waited).toBeLessThanOrEqual(Duration.toMillis(ModelRetry.UNREACHABLE_WINDOW) + 30_000)
    }),
  )

  it.effect("keeps a refused connection on the general allowance", () =>
    Effect.gen(function* () {
      expect(ModelRetry.isUnreachable(refused)).toBe(false)
      expect(yield* decisions(refused, 11)).toEqual([...Array(10).fill(true), false])
    }),
  )

  it.effect("doesn't spend the general allowance on an unreachable host", () =>
    Effect.gen(function* () {
      const policy = yield* SessionRunnerRetry.policy(SessionSchema.ID.make("ses_retry"))
      for (let i = 0; i < 20; i++) expect((yield* policy(input(dnsFailure))).retry).toBe(true)
      const results: boolean[] = []
      for (let i = 0; i < 11; i++) results.push((yield* policy(input(internal))).retry)
      expect(results).toEqual([...Array(10).fill(true), false])
    }),
  )
})

describe("ModelRetry.retryOneShot", () => {
  it.effect("doesn't replay a call whose response was cut off by the network going down", () =>
    Effect.gen(function* () {
      let calls = 0
      const cutOff = new AIError({
        reason: new TransportError({
          message: "Network is down",
          transport: "http",
          operation: "read",
          code: "ENETDOWN",
        }),
      })
      yield* ModelRetry.retryOneShot(Effect.suspend(() => (calls++, Effect.fail(cutOff)))).pipe(Effect.flip)
      expect(calls).toBe(1)
    }),
  )

  it.effect("doesn't replay a call cut off after a successful response that said to retry", () =>
    Effect.gen(function* () {
      let calls = 0
      const cutOff = new AIError({
        reason: new TransportError({
          message: "Connection lost while reading the response: ECONNRESET",
          transport: "http",
          operation: "read",
          code: "ECONNRESET",
          http: new HttpContext({ url: "https://example.com", status: 200, headers: { "x-should-retry": "true" } }),
        }),
      })
      yield* ModelRetry.retryOneShot(Effect.suspend(() => (calls++, Effect.fail(cutOff)))).pipe(Effect.flip)
      expect(calls).toBe(1)
    }),
  )
})

describe("toSessionError", () => {
  test("names the network when the provider's host can't be reached", () => {
    expect(toSessionError(dnsFailure)).toEqual({
      type: "provider.transport",
      message: "Can't reach opencode.ai. Check the network connection. (getaddrinfo ENOTFOUND opencode.ai)",
    })
    expect(toSessionError(refused)).toEqual({ type: "provider.transport", message: "Unable to connect" })
  })
})
