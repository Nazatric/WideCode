import { Recovery } from "@opencode/core/recovery"
import { SessionNotFoundError } from "@opencode/protocol/errors"
import { Effect } from "effect"
import { HttpApiBuilder, HttpApiSchema } from "effect/http-api"
import { Api } from "../api"

/**
 * `/api/recovery/*`. The service is global: provider health, cooldowns, and the policy belong to the device and its
 * accounts, not to a project directory, which is why these routes carry no Location middleware.
 */
export const RecoveryHandler = HttpApiBuilder.group(Api, "server.recovery", (handlers) =>
  Effect.gen(function* () {
    const recovery = yield* Recovery.Service
    return handlers
      .handle("recovery.health", () => recovery.health)
      .handle(
        "recovery.health.reset",
        Effect.fnUntraced(function* (ctx) {
          yield* recovery.resetHealth(ctx.payload.targetKey)
          return HttpApiSchema.NoContent.make()
        }),
      )
      .handle("recovery.policy.get", () => recovery.policy)
      .handle(
        "recovery.policy.put",
        Effect.fnUntraced(function* (ctx) {
          const policy = yield* recovery.updatePolicy(ctx.payload)
          return policy
        }),
      )
      .handle("recovery.network-state", (ctx) => recovery.setNetworkState(ctx.payload))
      .handle(
        "recovery.session.resume",
        Effect.fnUntraced(function* (ctx) {
          const state = yield* recovery.state(ctx.params.sessionID)
          if (state === undefined)
            return yield* new SessionNotFoundError({
              sessionID: ctx.params.sessionID,
              message: `No paused recovery for session ${ctx.params.sessionID}`,
            })
          // Release the parked step now instead of waiting for its scheduled wake.
          yield* recovery.resumeSession(ctx.params.sessionID)
          return HttpApiSchema.NoContent.make()
        }),
      )
  }),
)
