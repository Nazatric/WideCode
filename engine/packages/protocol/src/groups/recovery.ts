import { Recovery } from "@opencode/schema/recovery"
import { Session } from "@opencode/schema/session"
import { Schema } from "effect"
import { HttpApiEndpoint, HttpApiGroup, HttpApiSchema, OpenApi } from "effect/http-api"
import { SessionNotFoundError } from "../errors.js"

const HealthResetPayload = Schema.Struct({
  /** Reset one target, or every target when omitted. */
  targetKey: Schema.optional(Schema.String),
}).annotate({ identifier: "Recovery.HealthResetInput" })

const NetworkStateResponse = Schema.Struct({
  online: Schema.Boolean,
  metered: Schema.optional(Schema.Boolean),
  /** Whether backoff is currently paused for connectivity. */
  paused: Schema.Boolean,
}).annotate({ identifier: "Recovery.NetworkStateResponse" })

/**
 * WideCode's recovery control surface. These routes are global rather than per-Location: provider health, cooldowns,
 * the policy, and device connectivity are properties of the device and its accounts, not of a project directory.
 */
export const RecoveryGroup = HttpApiGroup.make("server.recovery")
  .add(
    HttpApiEndpoint.get("recovery.health", "/api/recovery/health", {
      success: Recovery.HealthResponse,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "recovery.health",
        summary: "Get provider health",
        description:
          "Return the circuit breaker state, consecutive failures, and cooldown expiry of every provider/model/account target the recovery engine has seen, plus the device connectivity the engine currently assumes.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.post("recovery.health.reset", "/api/recovery/health/reset", {
      payload: HealthResetPayload,
      success: HttpApiSchema.NoContent,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "recovery.health.reset",
        summary: "Reset provider health",
        description:
          "Clear the cooldown and close the circuit of one target, or of every target when no targetKey is given, so the next attempt tries it again immediately.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.get("recovery.policy.get", "/api/recovery/policy", {
      // The response always carries every field: the server resolves defaults before answering.
      success: Recovery.Policy,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "recovery.policy.get",
        summary: "Get recovery policy",
        description: "Return the effective recovery policy, with config defaults already applied.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.put("recovery.policy.put", "/api/recovery/policy", {
      payload: Recovery.Policy,
      success: Recovery.Policy,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "recovery.policy.put",
        summary: "Update recovery policy",
        description:
          "Replace the recovery policy at runtime and return it resolved. The policy is also what the `recovery` config block sets, so a config reload wins over a runtime update.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.post("recovery.network-state", "/api/recovery/network-state", {
      payload: Recovery.NetworkStatePayload,
      success: NetworkStateResponse,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "recovery.network-state",
        summary: "Report device connectivity",
        description:
          "Report whether the device is online and whether the connection is metered. While offline, recovery pauses its backoff and does not burn attempts; coming back online wakes it immediately.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.post("recovery.session.resume", "/api/recovery/session/:sessionID/resume", {
      params: { sessionID: Session.ID },
      success: HttpApiSchema.NoContent,
      error: [SessionNotFoundError],
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "recovery.session.resume",
        summary: "Resume a paused session",
        description:
          "Resume a step that recovery paused for the user (offline, exhausted cooldowns, or a credential that needs replacing) without waiting for the next scheduled wake.",
      }),
    ),
  )
  .annotateMerge(
    OpenApi.annotations({
      title: "recovery",
      description: "Automatic failure recovery, provider health, and authorized failover routes.",
    }),
  )
