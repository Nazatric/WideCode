export * as Recovery from "./recovery.js"

import { Schema } from "effect"
import { ephemeral, inventory } from "./event.js"
import { NonNegativeInt, PositiveInt, optional } from "./schema.js"

/**
 * WideCode's failure taxonomy. Every provider failure the recovery engine sees is resolved to exactly one of these
 * classes before any retry, credential refresh, compaction, or failover decision is taken, so the decision is a pure
 * function of the class rather than of the retry site that happened to catch the error.
 *
 * - `RATE_LIMIT_TRANSIENT`      burst/RPM/TPM throttle: the same target works again after the advertised delay.
 * - `QUOTA_WINDOW_EXHAUSTED`    a usage window (5h, daily, weekly, monthly) is spent: the target is dead until reset.
 * - `BILLING_OR_HARD_QUOTA`     the account itself cannot pay or is out of credit: only a human can fix it.
 * - `AUTH_RECOVERABLE`          the credential can be renewed (OAuth/STS): refresh once, then retry.
 * - `AUTH_TERMINAL`             the credential cannot be renewed (revoked key, wrong account): surface an action.
 * - `PROVIDER_OUTAGE`           the provider is unhealthy (5xx, overloaded, stalled stream, timeout).
 * - `MODEL_UNAVAILABLE`         the model is retired or not enabled for this account.
 * - `CONTEXT_EXHAUSTED`         the prompt no longer fits: compact, or fail over to a larger window.
 * - `NETWORK_TRANSIENT`         the device or the route to the provider is down; attempts are not burned.
 * - `INVALID_REQUEST_TERMINAL`  the request itself is wrong: retrying or failing over cannot help.
 */
export const FailureClass = Schema.Literals([
  "RATE_LIMIT_TRANSIENT",
  "QUOTA_WINDOW_EXHAUSTED",
  "BILLING_OR_HARD_QUOTA",
  "AUTH_RECOVERABLE",
  "AUTH_TERMINAL",
  "PROVIDER_OUTAGE",
  "MODEL_UNAVAILABLE",
  "CONTEXT_EXHAUSTED",
  "NETWORK_TRANSIENT",
  "INVALID_REQUEST_TERMINAL",
]).annotate({ identifier: "Recovery.FailureClass" })
export type FailureClass = typeof FailureClass.Type

/** What the orchestrator decided to do about a `ClassifiedFailure`. */
export const RecoveryAction = Schema.Literals([
  /** Wait out `retryAfterMs` (or the backoff) and retry the same target. */
  "wait_then_retry",
  /** Retry the same target immediately. */
  "retry",
  /** Skip to the next authorized healthy target in the fallback chain. */
  "failover",
  /** Refresh the credential once (single-flight), then retry. */
  "refresh_credential",
  /** Compact the history, then retry. */
  "compact",
  /** Stop burning attempts until the device is online again. */
  "pause_offline",
  /** A human must act: re-authenticate, replace a key, or add credit. */
  "await_user",
  /** No target is left; the step fails with `recovery.exhausted`. */
  "exhausted",
]).annotate({ identifier: "Recovery.Action" })
export type RecoveryAction = typeof RecoveryAction.Type

/** Circuit breaker state of one `(providerID, accountID, modelID)` target. */
export const CircuitState = Schema.Literals(["CLOSED", "OPEN", "HALF_OPEN"]).annotate({
  identifier: "Recovery.CircuitState",
})
export type CircuitState = typeof CircuitState.Type

/**
 * Which provider usage window a cooldown belongs to. `burst` is the short RPM/TPM bucket, `billing` is a hard account
 * limit that no clock will clear.
 */
export const LimitWindow = Schema.Literals(["burst", "5h", "daily", "weekly", "monthly", "billing"]).annotate({
  identifier: "Recovery.LimitWindow",
})
export type LimitWindow = typeof LimitWindow.Type

/** Durable phase of one recovery attempt for one session step. */
export const Phase = Schema.Literals([
  "WAITING_RETRY",
  "SWITCHING_TARGET",
  "COMPACTING",
  "AUTH_REFRESH",
  "PAUSED_OFFLINE",
  "PAUSED_NEEDS_USER",
  "RESOLVED",
  "EXHAUSTED",
]).annotate({ identifier: "Recovery.Phase" })
export type Phase = typeof Phase.Type

/** A concrete model target: provider, model, and optionally one of several accounts on that provider. */
export const Target = Schema.Struct({
  providerID: Schema.String,
  modelID: Schema.String,
  accountID: optional(Schema.String),
}).annotate({ identifier: "Recovery.Target" })
export type Target = typeof Target.Type

/** Stable identity of a target in the health registry and in `visitedTargets`. */
export const targetKey = (target: Target) => `${target.providerID}/${target.modelID}:${target.accountID ?? ""}`

/** One entry of a fallback chain. `priority` orders the chain; lower values are tried first. */
export const FallbackTarget = Schema.Struct({
  providerID: Schema.String,
  modelID: Schema.String,
  accountID: optional(Schema.String),
  priority: optional(Schema.Int),
}).annotate({ identifier: "Recovery.FallbackTarget" })
export type FallbackTarget = typeof FallbackTarget.Type

/** Per-failure-class attempt ceilings. */
export const MaxAttemptsPerTarget = Schema.Struct({
  rateLimit: optional(PositiveInt),
  outage: optional(PositiveInt),
  network: optional(PositiveInt),
  auth: optional(PositiveInt),
}).annotate({ identifier: "Recovery.MaxAttemptsPerTarget" })
export type MaxAttemptsPerTarget = typeof MaxAttemptsPerTarget.Type

export const CircuitBreakerPolicy = Schema.Struct({
  failureThreshold: optional(PositiveInt),
  openDurationMs: optional(NonNegativeInt),
  halfOpenMaxProbes: optional(PositiveInt),
}).annotate({ identifier: "Recovery.CircuitBreakerPolicy" })
export type CircuitBreakerPolicy = typeof CircuitBreakerPolicy.Type

/**
 * The recovery policy. It is both the `recovery` block of the OpenCode config and the payload of
 * `GET/PUT /api/recovery/policy`, so the app can edit it without hand-editing JSON. Every field is optional here; the
 * effective values come from `@opencode/schema/config/recovery`'s `resolve`.
 */
export const Policy = Schema.Struct({
  enabled: optional(Schema.Boolean),
  /** `"provider/model"`, or `"*"` for a default chain. Each entry is one ordered chain. */
  fallbackChains: optional(Schema.Record(Schema.String, Schema.Array(FallbackTarget))),
  /** A `Retry-After` above this is served by failing over instead of by waiting. */
  fastFallbackThresholdMs: optional(NonNegativeInt),
  maxAttemptsPerTarget: optional(MaxAttemptsPerTarget),
  /** Wall-clock budget for one session step's recovery, `0` to disable retries. */
  maxElapsedMsPerStep: optional(NonNegativeInt),
  circuitBreaker: optional(CircuitBreakerPolicy),
  /** How long a finished-but-unreconciled step stays resumable after a process kill. */
  autoResumeOnRestartTtlMs: optional(NonNegativeInt),
  /** While the device is offline, prefer local (loopback) providers over failing the step. */
  preferLocalOnOffline: optional(Schema.Boolean),
  /** Keep using the model the step failed over to for the rest of the session. */
  pinFallbackForSession: optional(Schema.Boolean),
  /** Per-chunk stream idle timeout; a stalled SSE stream fails as `PROVIDER_OUTAGE`. */
  chunkTimeoutMs: optional(NonNegativeInt),
}).annotate({ identifier: "Recovery.Policy" })
export type Policy = typeof Policy.Type

/** The effective policy after defaults are applied; see `@opencode/schema/config/recovery`. */
export interface ResolvedPolicy {
  readonly enabled: boolean
  readonly fallbackChains: Record<string, ReadonlyArray<FallbackTarget>>
  readonly fastFallbackThresholdMs: number
  readonly maxAttemptsPerTarget: {
    readonly rateLimit: number
    readonly outage: number
    readonly network: number
    readonly auth: number
  }
  readonly maxElapsedMsPerStep: number
  readonly circuitBreaker: {
    readonly failureThreshold: number
    readonly openDurationMs: number
    readonly halfOpenMaxProbes: number
  }
  readonly autoResumeOnRestartTtlMs: number
  readonly preferLocalOnOffline: boolean
  readonly pinFallbackForSession: boolean
  readonly chunkTimeoutMs: number
}

/** A classified failure plus the evidence that produced it. */
export const ClassifiedFailure = Schema.Struct({
  failureClass: FailureClass,
  action: RecoveryAction,
  message: Schema.String,
  status: optional(Schema.Int),
  target: optional(Target),
  /** Advertised wait, in milliseconds, before the same target is worth trying again. */
  retryAfterMs: optional(NonNegativeInt),
  /** Absolute time the provider's window resets, derived from headers or usage metadata. */
  resetAtMs: optional(NonNegativeInt),
  limitWindow: optional(LimitWindow),
  /** Whether the credential behind `target` can be renewed without a human. */
  credentialRefreshable: optional(Schema.Boolean),
  /** Set when the classification came from a text heuristic rather than a status/structured code. */
  heuristic: optional(Schema.Boolean),
}).annotate({ identifier: "Recovery.ClassifiedFailure" })
export type ClassifiedFailure = typeof ClassifiedFailure.Type

/** Persisted health of one target, shared by every session and subagent in the process. */
export const ProviderHealthSnapshot = Schema.Struct({
  targetKey: Schema.String,
  circuitState: CircuitState,
  consecutiveFailures: NonNegativeInt,
  cooldownUntilMs: optional(NonNegativeInt),
  lastFailureClass: optional(FailureClass),
  lastErrorSummary: optional(Schema.String),
  updatedAtMs: NonNegativeInt,
}).annotate({ identifier: "Recovery.ProviderHealthSnapshot" })
export type ProviderHealthSnapshot = typeof ProviderHealthSnapshot.Type

/** Persisted state of one in-flight session step, used to resume after an Android process kill. */
export const SessionState = Schema.Struct({
  sessionID: Schema.String,
  stepID: Schema.String,
  originalModelRef: Target,
  activeModelRef: Target,
  phase: Phase,
  attempt: NonNegativeInt,
  nextWakeAtMs: optional(NonNegativeInt),
  visitedTargets: Schema.Array(Target),
  lastError: optional(ClassifiedFailure),
  updatedAtMs: NonNegativeInt,
}).annotate({ identifier: "Recovery.SessionState" })
export type SessionState = typeof SessionState.Type

/** What the Android app reports from `ConnectivityManager`. */
export const NetworkStatePayload = Schema.Struct({
  online: Schema.Boolean,
  metered: optional(Schema.Boolean),
}).annotate({ identifier: "Recovery.NetworkStatePayload" })
export type NetworkStatePayload = typeof NetworkStatePayload.Type

export const HealthResponse = Schema.Struct({
  online: Schema.Boolean,
  metered: optional(Schema.Boolean),
  targets: Schema.Array(ProviderHealthSnapshot),
}).annotate({ identifier: "Recovery.HealthResponse" })
export type HealthResponse = typeof HealthResponse.Type

const eventBase = {
  sessionID: optional(Schema.String),
  stepID: optional(Schema.String),
  target: optional(Target),
  failureClass: optional(FailureClass),
  message: optional(Schema.String),
}

/** A retry was scheduled; `wakeAtMs` is when the orchestrator will act on it. */
const RetryScheduled = ephemeral({
  type: "recovery.retry_scheduled",
  schema: { ...eventBase, attempt: NonNegativeInt, wakeAtMs: NonNegativeInt, reason: optional(Schema.String) },
})
/** The step moved to another model, account, or provider. */
const ModelSwitched = ephemeral({
  type: "recovery.model_switched",
  schema: { ...eventBase, from: optional(Target), attempt: NonNegativeInt },
})
/** A human must re-authenticate, replace a key, or add credit. */
const AuthRequired = ephemeral({
  type: "recovery.auth_required",
  schema: { ...eventBase, credentialID: optional(Schema.String), integrationID: optional(Schema.String) },
})
/** Backoff is paused because the device lost connectivity; no attempt was burned. */
const PausedOffline = ephemeral({ type: "recovery.paused_offline", schema: { ...eventBase } })
/** Every authorized target is exhausted or cooling down. */
const Exhausted = ephemeral({ type: "recovery.exhausted", schema: { ...eventBase } })
/** The step recovered; the session continues on `target`. */
const Resolved = ephemeral({ type: "recovery.resolved", schema: { ...eventBase, attempt: NonNegativeInt } })

export const Event = {
  RetryScheduled,
  ModelSwitched,
  AuthRequired,
  PausedOffline,
  Exhausted,
  Resolved,
  Definitions: inventory(
    RetryScheduled,
    ModelSwitched,
    AuthRequired,
    PausedOffline,
    Exhausted,
    Resolved,
  ),
}
