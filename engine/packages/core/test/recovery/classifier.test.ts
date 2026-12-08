import { describe, expect } from "bun:test"
import { Effect } from "effect"
import { AIError, AuthenticationError, InvalidRequestError, ProviderInternalError, QuotaExceededError, RateLimitError, TransportError } from "@opencode/ai/effect"
import { Recovery } from "@opencode/schema/recovery"
import { RecoveryClassifier } from "../../src/recovery/classifier.js"
import { RecoveryFallback } from "../../src/recovery/fallback.js"
import { ConfigRecovery } from "@opencode/schema/config/recovery"
import { it } from "../lib/effect.js"

const target = (providerID: string, modelID: string, accountID?: string): Recovery.Target => ({
  providerID,
  modelID,
  ...(accountID === undefined ? {} : { accountID }),
})

const online = { networkOnline: true, credentialRefreshable: false }

describe("recovery classifier", () => {
  it.effect("maps every AI failure reason onto the taxonomy", () =>
    Effect.sync(() => {
      const classify = (reason: unknown, context = online) =>
        RecoveryClassifier.classify({ cause: new AIError({ reason: reason as never }), context })

      expect(
        classify(new RateLimitError({ message: "slow down", retryAfterMs: 5_000, limitWindow: "burst" })),
      ).toMatchObject({ failureClass: "RATE_LIMIT_TRANSIENT", action: "wait_then_retry", retryAfterMs: 5_000 })

      // A long advertised wait is served by failing over, not by holding the session.
      expect(
        classify(new RateLimitError({ message: "slow down", retryAfterMs: 120_000 })).action,
      ).toBe("failover")

      expect(
        classify(new QuotaExceededError({ message: "weekly limit", limitWindow: "weekly", resetAtMs: 1 })),
      ).toMatchObject({ failureClass: "QUOTA_WINDOW_EXHAUSTED", action: "failover" })

      expect(
        classify(new QuotaExceededError({ message: "insufficient quota", limitWindow: "billing" })),
      ).toMatchObject({ failureClass: "BILLING_OR_HARD_QUOTA", action: "failover" })

      expect(classify(new AuthenticationError({ message: "bad key" }))).toMatchObject({
        failureClass: "AUTH_TERMINAL",
        action: "await_user",
      })

      expect(classify(new AuthenticationError({ message: "expired" }), { ...online, credentialRefreshable: true })).toMatchObject({
        failureClass: "AUTH_RECOVERABLE",
        action: "refresh_credential",
      })

      expect(classify(new ProviderInternalError({ message: "529 overloaded" }))).toMatchObject({
        failureClass: "PROVIDER_OUTAGE",
        action: "failover",
      })

      expect(
        classify(new TransportError({ message: "Timed out", transport: "http", operation: "read", code: "Timeout" })),
      ).toMatchObject({ failureClass: "PROVIDER_OUTAGE" })

      expect(
        classify(new TransportError({ message: "no route", transport: "http", operation: "request", code: "ENETUNREACH" })),
      ).toMatchObject({ failureClass: "NETWORK_TRANSIENT" })

      expect(
        classify(new InvalidRequestError({ message: "context_length_exceeded", classification: "context-overflow" })),
      ).toMatchObject({ failureClass: "CONTEXT_EXHAUSTED", action: "compact" })

      expect(classify(new InvalidRequestError({ message: "model_not_found" }))).toMatchObject({
        failureClass: "MODEL_UNAVAILABLE",
        action: "failover",
      })

      expect(classify(new InvalidRequestError({ message: "invalid parameter" }))).toMatchObject({
        failureClass: "INVALID_REQUEST_TERMINAL",
        action: "await_user",
      })
    }),
  )

  it.effect("classifies session-level quota, auth, and budget errors", () =>
    Effect.sync(() => {
      const classify = (error: Parameters<typeof RecoveryClassifier.classify>[0]["error"]) =>
        RecoveryClassifier.classify({ error, context: online })

      expect(
        classify({ type: "provider.go-limit", message: "OpenCode Go weekly usage limit reached." }),
      ).toMatchObject({ failureClass: "QUOTA_WINDOW_EXHAUSTED", limitWindow: "weekly" })

      expect(classify({ type: "provider.go-limit", message: "OpenCode Go 5 hourly usage limit reached." })).toMatchObject({
        failureClass: "QUOTA_WINDOW_EXHAUSTED",
        limitWindow: "5h",
      })

      expect(classify({ type: "provider.budget-limit", message: "Workspace usage limit reached." })).toMatchObject({
        failureClass: "BILLING_OR_HARD_QUOTA",
      })

      expect(classify({ type: "provider.model-budget-limit", message: "spend limit" })).toMatchObject({
        failureClass: "BILLING_OR_HARD_QUOTA",
      })

      expect(classify({ type: "provider.free-limit", message: "free usage" })).toMatchObject({
        failureClass: "BILLING_OR_HARD_QUOTA",
      })

      expect(classify({ type: "provider.auth", message: "reconnect", status: 401 })).toMatchObject({
        failureClass: "AUTH_RECOVERABLE",
      })

      expect(classify({ type: "provider.no-route", message: "no route" })).toMatchObject({
        failureClass: "MODEL_UNAVAILABLE",
      })
    }),
  )

  it.effect("treats every failure as a network failure while the device is offline", () =>
    Effect.sync(() => {
      const classified = RecoveryClassifier.classify({
        cause: new AIError({ reason: new ProviderInternalError({ message: "503" }) }),
        context: { networkOnline: false, credentialRefreshable: true },
      })
      expect(classified).toMatchObject({ failureClass: "NETWORK_TRANSIENT", action: "pause_offline" })
      // A request the provider rejected on its merits is not a connectivity problem.
      expect(
        RecoveryClassifier.classify({
          cause: new AIError({ reason: new InvalidRequestError({ message: "bad parameter" }) }),
          context: { networkOnline: false, credentialRefreshable: false },
        }).failureClass,
      ).toBe("INVALID_REQUEST_TERMINAL")
    }),
  )

  it.effect("only retries burst throttles and outages against the same target", () =>
    Effect.sync(() => {
      expect(RecoveryClassifier.retryableOnSameTarget("RATE_LIMIT_TRANSIENT")).toBe(true)
      expect(RecoveryClassifier.retryableOnSameTarget("PROVIDER_OUTAGE")).toBe(true)
      expect(RecoveryClassifier.retryableOnSameTarget("QUOTA_WINDOW_EXHAUSTED")).toBe(false)
      expect(RecoveryClassifier.persistsCooldown("NETWORK_TRANSIENT")).toBe(false)
    }),
  )
})

const capability = (overrides: Partial<RecoveryFallback.ModelCapability> = {}): RecoveryFallback.ModelCapability => ({
  tools: true,
  modalities: ["text", "image", "pdf"],
  contextLimit: 200_000,
  local: false,
  ...overrides,
})

const policy = (fallbackChains: Record<string, ReadonlyArray<Recovery.FallbackTarget>>) =>
  ConfigRecovery.resolve({ fallbackChains })

const anyModel = () => Effect.succeed(capability())

describe("recovery fallback resolver", () => {
  it.effect("walks the specific chain before the wildcard chain", () =>
    Effect.gen(function* () {
      const resolved = yield* RecoveryFallback.resolve({
        policy: policy({
          "*": [{ providerID: "wild", modelID: "w" }],
          "anthropic/claude": [{ providerID: "exact", modelID: "e" }],
          "anthropic/*": [{ providerID: "family", modelID: "f" }],
        }),
        current: target("anthropic", "claude"),
        visited: [],
        requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
        networkOnline: true,
        capabilities: anyModel,
        allow: () => Effect.succeed(true),
      })
      expect(resolved).toEqual({ providerID: "exact", modelID: "e" })
    }),
  )

  it.effect("never revisits a target, so a cyclic chain terminates", () =>
    Effect.gen(function* () {
      const resolved = yield* RecoveryFallback.resolve({
        policy: policy({
          "*": [
            { providerID: "a", modelID: "1" },
            { providerID: "b", modelID: "2" },
          ],
        }),
        current: target("a", "1"),
        visited: [target("a", "1"), target("b", "2")],
        requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
        networkOnline: true,
        capabilities: anyModel,
        allow: () => Effect.succeed(true),
      })
      expect(resolved).toBeUndefined()
    }),
  )

  it.effect("skips targets that are open or cooling down", () =>
    Effect.gen(function* () {
      const resolved = yield* RecoveryFallback.resolve({
        policy: policy({
          "*": [
            { providerID: "cooling", modelID: "1" },
            { providerID: "healthy", modelID: "2" },
          ],
        }),
        current: target("start", "0"),
        visited: [],
        requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
        networkOnline: true,
        capabilities: anyModel,
        allow: (key) => Effect.succeed(!key.startsWith("cooling")),
      })
      expect(resolved).toEqual({ providerID: "healthy", modelID: "2" })
    }),
  )

  it.effect("gates on tools, modalities, and the context window", () =>
    Effect.gen(function* () {
      const requirement = { tools: true, modalities: ["text", "pdf"] as const, estimatedPromptTokens: 150_000 }
      const lookup = (t: Recovery.Target) =>
        Effect.succeed(
          t.providerID === "no-tools"
            ? capability({ tools: false })
            : t.providerID === "no-pdf"
              ? capability({ modalities: ["text"] })
              : t.providerID === "small"
                ? capability({ contextLimit: 32_000 })
                : t.providerID === "unknown"
                  ? undefined
                  : capability(),
        )
      const resolved = yield* RecoveryFallback.resolve({
        policy: policy({
          "*": [
            { providerID: "no-tools", modelID: "1" },
            { providerID: "no-pdf", modelID: "2" },
            { providerID: "small", modelID: "3" },
            { providerID: "unknown", modelID: "4" },
            { providerID: "good", modelID: "5" },
          ],
        }),
        current: target("start", "0"),
        visited: [],
        requirement: { ...requirement, modalities: [...requirement.modalities] },
        networkOnline: true,
        capabilities: lookup,
        allow: () => Effect.succeed(true),
      })
      expect(resolved).toEqual({ providerID: "good", modelID: "5" })

      // The rejection reasons are explainable, not silent.
      expect(RecoveryFallback.rejection(capability({ tools: false }), { ...requirement, modalities: ["text"] })).toBe(
        "missing-tools",
      )
      expect(RecoveryFallback.rejection(capability({ modalities: ["text"] }), { ...requirement, tools: false })).toBe(
        "missing-modality:pdf",
      )
      expect(RecoveryFallback.rejection(undefined, { ...requirement, tools: false })).toBe("unknown-capabilities")
    }),
  )

  it.effect("routes to a local model while offline when the policy prefers it", () =>
    Effect.gen(function* () {
      const lookup = (t: Recovery.Target) =>
        Effect.succeed(capability({ local: t.providerID === "ollama" }))
      const resolved = yield* RecoveryFallback.resolve({
        policy: policy({
          "*": [
            { providerID: "cloud", modelID: "1" },
            { providerID: "ollama", modelID: "llama" },
          ],
        }),
        current: target("start", "0"),
        visited: [],
        requirement: { tools: true, modalities: ["text"], estimatedPromptTokens: 1_000 },
        networkOnline: false,
        capabilities: lookup,
        allow: () => Effect.succeed(true),
      })
      expect(resolved).toEqual({ providerID: "ollama", modelID: "llama" })
    }),
  )
})

describe("history sanitizer", () => {
  it.effect("strips provider-private thinking and keeps tool call/result pairs consistent", () =>
    Effect.sync(() => {
      const history = [
        {
          role: "assistant",
          content: [
            { type: "thinking", thinking: "private", signature: "EqQBCkYIBxgCKk..." },
            { type: "text", text: "Running the tool." },
            { type: "tool_use", id: "toolu_01.weird-id/with:chars", name: "read", input: { path: "a" } },
          ],
        },
        {
          role: "user",
          content: [{ type: "tool_result", tool_use_id: "toolu_01.weird-id/with:chars", content: "contents" }],
        },
      ]

      const result = RecoveryFallback.sanitizeHistoryForTarget({
        messages: history,
        fromProviderID: "anthropic",
        toProviderID: "openai",
      })

      const messages = result.messages as Array<{ content: Array<Record<string, unknown>> }>
      expect(messages[0].content.some((block) => block.type === "thinking")).toBe(false)
      const call = messages[0].content.find((block) => block.type === "tool_use")
      const output = messages[1].content.find((block) => block.type === "tool_result")
      // Both halves of the pair point at the same, provider-legal id.
      expect(call?.id).toBe(output?.tool_use_id)
      expect(String(call?.id)).toMatch(/^[A-Za-z0-9_-]{1,40}$/)
      expect(result.removed).toContain("thinking:anthropic")
    }),
  )

  it.effect("drops OpenAI item references that the next provider cannot resolve", () =>
    Effect.sync(() => {
      const history = [
        {
          role: "assistant",
          content: [{ type: "item_reference", id: "msg_abc" }, { type: "output_text", text: "hi" }],
        },
      ]
      const result = RecoveryFallback.sanitizeHistoryForTarget({
        messages: history,
        fromProviderID: "openai",
        toProviderID: "anthropic",
      })
      const messages = result.messages as Array<{ content: Array<Record<string, unknown>> }>
      expect(messages[0].content.some((block) => block.type === "item_reference")).toBe(false)
      expect(result.removed.some((note) => note.startsWith("item_reference:"))).toBe(true)
    }),
  )

  it.effect("leaves a same-provider history untouched", () =>
    Effect.sync(() => {
      const history = [{ role: "assistant", content: [{ type: "thinking", thinking: "x", signature: "sig" }] }]
      const result = RecoveryFallback.sanitizeHistoryForTarget({
        messages: history,
        fromProviderID: "anthropic",
        toProviderID: "anthropic",
      })
      expect(result.messages).toEqual(history)
      expect(result.removed).toEqual([])
    }),
  )

  it.effect("normalizes tool ids deterministically per provider", () =>
    Effect.sync(() => {
      expect(RecoveryFallback.normalizeToolCallID("call_1", "openai")).toBe("call_1")
      expect(RecoveryFallback.normalizeToolCallID("a/b:c", "openai")).toBe("a_b_c")
      const long = "x".repeat(120)
      const normalized = RecoveryFallback.normalizeToolCallID(long, "openai")
      expect(normalized).toHaveLength(40)
      expect(RecoveryFallback.normalizeToolCallID(long, "openai")).toBe(normalized)
    }),
  )
})
