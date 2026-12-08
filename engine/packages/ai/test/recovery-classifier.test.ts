import { describe, expect, test } from "bun:test"
import { Deferred, Effect, Fiber, Layer } from "effect"
import * as TestClock from "effect/testing/TestClock"
import { AI, ai, Message } from "../src/effect.js"
import { RequestExecutor } from "../src/route/executor.js"
import { classifyProviderFailure, isContextOverflowMessage, resetAtFrom } from "../src/provider-error.js"
import { OpenAI } from "../src/providers/openai.js"
import { dynamicResponse, handlerLayer } from "./lib/http.js"
import { deltaChunk, finishChunk } from "./lib/openai-chunks.js"
import { sseEvents, sseRaw } from "./lib/sse.js"
import { it } from "./lib/effect.js"

const openai = OpenAI.openai({ baseURL: "https://api.openai.test/v1/", apiKey: "test" })
const model = openai.model("gpt-4.1-mini", { api: "chat-completions" })
const SSE = { headers: { "content-type": "text/event-stream" } }

describe("WideCode recovery classification", () => {
  test("a throttled burst with Retry-After is transient, not an exhausted quota window (#59752)", () => {
    const reason = classifyProviderFailure({
      message: "rate limit exhausted",
      status: 429,
      rawBody: JSON.stringify({ error: { message: "rate limit exhausted", type: "rate_limit_error" } }),
      retryAfterMs: 5_000,
    })

    expect(reason._tag).toBe("RateLimit")
    expect(reason._tag === "RateLimit" ? reason.retryAfterMs : undefined).toBe(5_000)
    expect(reason._tag === "RateLimit" ? reason.limitWindow : undefined).toBe("burst")
  })

  test("an absurd Retry-After cannot make classification throw", () => {
    // Providers do send `Retry-After: 1e20`; the reason schema only accepts safe non-negative integers, so the
    // deadline is clamped instead of failing validation inside the classifier.
    const reason = classifyProviderFailure({
      message: "Too many requests",
      status: 429,
      responseHeaders: { "retry-after": "1e20" },
      retryAfterMs: Number.MAX_SAFE_INTEGER,
    })

    expect(reason._tag).toBe("RateLimit")
    const resetAtMs = reason._tag === "RateLimit" ? reason.resetAtMs : undefined
    expect(resetAtMs === undefined || (Number.isSafeInteger(resetAtMs) && resetAtMs >= 0)).toBe(true)

    const plain = classifyProviderFailure({
      message: "overloaded",
      status: 529,
      retryAfterMs: Number.POSITIVE_INFINITY,
    })
    expect(plain._tag).toBe("ProviderInternal")
    const plainReset = plain._tag === "ProviderInternal" ? plain.resetAtMs : undefined
    expect(plainReset === undefined || Number.isSafeInteger(plainReset)).toBe(true)
  })

  test("a per-minute token throttle is a rate limit, not context overflow (#58794)", () => {
    expect(isContextOverflowMessage("too many tokens per minute")).toBe(false)
    expect(isContextOverflowMessage("Too many tokens per minute, please retry shortly")).toBe(false)
    expect(isContextOverflowMessage("You have too many tokens per day")).toBe(false)
    // A real overflow phrase still classifies as overflow.
    expect(isContextOverflowMessage("context length exceeded")).toBe(true)

    const reason = classifyProviderFailure({
      message: "too many tokens per minute",
      status: 429,
      rawBody: JSON.stringify({ error: { message: "too many tokens per minute", code: "token_quota_exceeded" } }),
    })
    expect(reason._tag).toBe("RateLimit")
    expect(reason._tag === "RateLimit" ? reason.limitWindow : undefined).toBe("burst")
  })

  test("a spent OpenCode Go window is a quota with its window and reset time", () => {
    const body = JSON.stringify({
      type: "error",
      error: {
        type: "GoUsageLimitError",
        message: "Usage limit reached",
        metadata: { limitName: "weekly", resetAt: "2026-12-15T00:00:00Z" },
      },
    })
    const reason = classifyProviderFailure({ message: "Usage limit reached", status: 429, rawBody: body })

    expect(reason._tag).toBe("QuotaExceeded")
    expect(reason._tag === "QuotaExceeded" ? reason.limitWindow : undefined).toBe("weekly")
  })

  test("a bare Go usage-limit failure still reports the quota class", () => {
    const reason = classifyProviderFailure({ message: "GoUsageLimitError", status: 429, rawBody: "GoUsageLimitError" })
    expect(reason._tag).toBe("QuotaExceeded")
  })

  test("billing and hard quota refusals report the billing window", () => {
    for (const input of [
      { message: "insufficient_quota", status: 402, rawBody: JSON.stringify({ error: { code: "insufficient_quota" } }) },
      {
        message: "Your credit balance is too low",
        status: 400,
        rawBody: JSON.stringify({ error: { type: "invalid_request_error", code: "insufficient_quota" } }),
      },
      {
        message: "provider.budget-limit",
        status: 429,
        rawBody: JSON.stringify({ error: { type: "BudgetLimitError", code: "budget_limit_error" } }),
      },
    ]) {
      const reason = classifyProviderFailure(input)
      expect(reason._tag).toBe("QuotaExceeded")
      expect(reason._tag === "QuotaExceeded" ? reason.limitWindow : undefined).toBe("billing")
    }
  })

  test("a 400 context_length_exceeded stays a context overflow", () => {
    const reason = classifyProviderFailure({
      message: "context_length_exceeded",
      status: 400,
      rawBody: JSON.stringify({ error: { code: "context_length_exceeded", message: "context_length_exceeded" } }),
    })

    expect(reason._tag).toBe("InvalidRequest")
    expect(reason._tag === "InvalidRequest" ? reason.classification : undefined).toBe("context-overflow")
  })

  test("reset headers become absolute deadlines", () => {
    const now = 1_700_000_000_000
    expect(resetAtFrom("1700000010", now)).toBe(1_700_000_010_000)
    expect(resetAtFrom("1700000010000", now)).toBe(1_700_000_010_000)
    expect(resetAtFrom("6m0s", now)).toBe(now + 360_000)
    expect(resetAtFrom("2026-12-15T00:00:00Z", now)).toBe(Date.parse("2026-12-15T00:00:00Z"))
    expect(resetAtFrom(undefined, now)).toBeUndefined()
  })

  test("an advertised Retry-After resets the quota deadline on the reason", () => {
    const reason = classifyProviderFailure({
      message: "Weekly/Monthly Limit Exhausted. Your limit will reset at 2026-10-01 00:00:00",
      status: 429,
      rawBody: JSON.stringify({ error: { code: "1310", message: "Weekly/Monthly Limit Exhausted" } }),
      retryAfterMs: 60_000,
    })
    expect(reason._tag).toBe("QuotaExceeded")
    if (reason._tag !== "QuotaExceeded") throw new Error("expected a quota refusal")
    expect(reason.limitWindow).toBe("weekly")
    // The advertised wait becomes an absolute deadline, which is what the cooldown is persisted from.
    expect(reason.resetAtMs).toBeGreaterThan(Date.now())
  })
})

// A server that sends one delta and then stalls forever: the exact shape of a hung provider SSE socket.
const stalledServer = Effect.gen(function* () {
  const stalled = yield* Deferred.make<void>()
  const layer = dynamicResponse((input) =>
    Effect.sync(() =>
      input.respond(
        new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(
              new TextEncoder().encode(sseRaw(`data: ${JSON.stringify(deltaChunk({ content: "Hi" }))}`)),
            )
          },
          async pull() {
            Deferred.doneUnsafe(stalled, Effect.void)
            await new Promise<void>(() => {})
          },
        }),
        SSE,
      ),
    ),
  )
  return { layer, stalled }
})

describe("WideCode chunk idle timeout (#46692)", () => {
  it.effect("aborts a stalled stream at the configured chunk timeout instead of hanging", () =>
    Effect.gen(function* () {
      const server = yield* stalledServer
      const fiber = yield* ai
        .generate(ai.request({ model, prompt: "Hello", http: { timeout: { chunk: 45_000 } } }))
        .pipe(Effect.provide(server.layer), Effect.flip, Effect.forkChild({ startImmediately: true }))
      yield* Deferred.await(server.stalled)
      yield* Effect.yieldNow
      yield* TestClock.adjust("45 seconds")
      const error = yield* Fiber.join(fiber)

      // The failure is a transport timeout, which the recovery classifier maps to PROVIDER_OUTAGE.
      expect(error.reason).toMatchObject({ _tag: "Transport", transport: "http", operation: "read", code: "Timeout" })
      expect(error.reason.http).toMatchObject({ status: 200 })

    }),
  )

  it.effect("still completes when the stream keeps producing within the timeout", () =>
    Effect.gen(function* () {
      const server = dynamicResponse((input) =>
        Effect.sleep("1 second").pipe(
          Effect.as(input.respond(sseEvents(deltaChunk({ content: "Hi" }), finishChunk("stop")), SSE)),
        ),
      )
      const fiber = yield* ai
        .generate(ai.request({ model, prompt: "Hello", http: { timeout: { chunk: 45_000 } } }))
        .pipe(Effect.provide(server), Effect.forkChild({ startImmediately: true }))
      yield* TestClock.adjust("2 seconds")
      const response = yield* Fiber.join(fiber)
      expect(Message.text(response.message)).toBe("Hi")
    }),
  )

  it.effect("applies the policy chunk timeout through the real executor without bypassing it", () =>
    Effect.gen(function* () {
      const calls: Array<string> = []
      const executor = RequestExecutor.layer.pipe(
        Layer.provide(
          handlerLayer((input) =>
            Effect.sync(() => {
              calls.push(input.request.url)
              return input.respond(sseEvents(deltaChunk({ content: "Hi" }), finishChunk("stop")), SSE)
            }),
          ),
        ),
      )
      const response = yield* ai
        .generate(ai.request({ model, prompt: "Hello", http: { timeout: { chunk: 45_000 } } }))
        .pipe(Effect.provide(AI.layerWith(executor)))
      expect(Message.text(response.message)).toBe("Hi")
      expect(calls).toHaveLength(1)
    }),
  )
})
