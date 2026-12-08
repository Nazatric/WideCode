import { describe, expect } from "bun:test"
import { Effect, Fiber, Stream } from "effect"
import { Bus } from "@opencode/core/bus"
import { Database } from "@opencode/core/database/database"
import { AppNodeBuilder } from "@opencode/core/effect/app-node-builder"
import { Recovery as RecoverySchema } from "@opencode/schema/recovery"
import { LayerNode } from "@opencode/util/effect/layer-node"
import { publish } from "../../src/recovery/index.js"
import { testEffect } from "../lib/effect.js"

const it = testEffect(AppNodeBuilder.build(LayerNode.group([Database.node, Bus.node])))

/** Runs `publish` and returns the single payload the typed subscription saw. */
const relayed = <D extends RecoverySchema.Event.Definitions[number]>(
  definition: D,
  type: Parameters<typeof publish>[1],
  data: Record<string, unknown>,
) =>
  Effect.gen(function* () {
    const bus = yield* Bus.Service
    const fiber = yield* bus
      .subscribe(definition)
      .pipe(Stream.take(1), Stream.runCollect, Effect.forkScoped)
    yield* Effect.yieldNow
    yield* publish(bus, type, data)
    const [event] = Array.from(yield* Fiber.join(fiber))
    // Ephemeral payloads carry their fields under `data`, next to the envelope.
    return { type: event.type, data: event.data }
  })

describe("recovery events on the bus", () => {
  it.effect("publishes a scheduled retry with its wake-up time", () =>
    Effect.gen(function* () {
      const event = yield* relayed(RecoverySchema.Event.RetryScheduled, "retry_scheduled", {
        sessionID: "ses_1",
        stepID: "step_1",
        attempt: 2,
        wakeAtMs: 1_700_000_000_000,
        reason: "rate limited",
      })
      expect(event.type).toBe("recovery.retry_scheduled")
      expect(event.data.sessionID).toBe("ses_1")
      expect(event.data.stepID).toBe("step_1")
      expect(event.data.attempt).toBe(2)
      expect(event.data.wakeAtMs).toBe(1_700_000_000_000)
      expect(event.data.reason).toBe("rate limited")
    }),
  )

  it.effect("publishes a model switch with the target it moved away from", () =>
    Effect.gen(function* () {
      const from = { providerID: "anthropic", modelID: "claude" }
      const event = yield* relayed(RecoverySchema.Event.ModelSwitched, "model_switched", {
        sessionID: "ses_2",
        attempt: 1,
        target: { providerID: "google", modelID: "gemini" },
        from,
      })
      expect(event.type).toBe("recovery.model_switched")
      expect(event.data.from).toEqual(from)
      expect(event.data.target).toEqual({ providerID: "google", modelID: "gemini" })
    }),
  )

  it.effect("publishes the three states that need no attempt count", () =>
    Effect.gen(function* () {
      const auth = yield* relayed(RecoverySchema.Event.AuthRequired, "auth_required", {
        sessionID: "ses_3",
        failureClass: "AUTH_TERMINAL",
        message: "invalid key",
      })
      expect(auth.type).toBe("recovery.auth_required")
      expect(auth.data.failureClass).toBe("AUTH_TERMINAL")
      expect(auth.data.message).toBe("invalid key")

      const paused = yield* relayed(RecoverySchema.Event.PausedOffline, "paused_offline", { sessionID: "ses_4" })
      expect(paused.type).toBe("recovery.paused_offline")
      expect(paused.data.sessionID).toBe("ses_4")

      const exhausted = yield* relayed(RecoverySchema.Event.Exhausted, "exhausted", { sessionID: "ses_5" })
      expect(exhausted.type).toBe("recovery.exhausted")
    }),
  )

  it.effect("publishes a resolution with the attempt that finally worked", () =>
    Effect.gen(function* () {
      const event = yield* relayed(RecoverySchema.Event.Resolved, "resolved", { sessionID: "ses_6", attempt: 3 })
      expect(event.type).toBe("recovery.resolved")
      expect(event.data.attempt).toBe(3)
    }),
  )

  it.effect("drops fields the event does not declare instead of failing the step", () =>
    Effect.gen(function* () {
      const event = yield* relayed(RecoverySchema.Event.Exhausted, "exhausted", {
        sessionID: "ses_7",
        stack: "Error: secret",
        credential: "sk-not-for-the-wire",
      })
      expect(event.type).toBe("recovery.exhausted")
      expect(event.data).not.toHaveProperty("stack")
      expect(event.data).not.toHaveProperty("credential")
    }),
  )
})
