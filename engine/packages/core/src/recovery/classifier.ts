export * as RecoveryClassifier from "./classifier.js"

import { AIError } from "@opencode/ai/effect"
import { Recovery } from "@opencode/schema/recovery"
import { SessionError } from "@opencode/schema/session-error"

/**
 * WideCode's classifier. `@opencode/ai` already resolves a provider response to an `AIError` reason; this module adds the
 * three things the reason does not know:
 *
 * 1. session-level budget/Go/Plan refusals, which only `toSessionError` phrases,
 * 2. whether the credential behind the failing target can be renewed without a human,
 * 3. whether the device is online at all.
 *
 * Nothing here performs I/O or waits, so the decision is reproducible in tests by construction.
 */
export interface Context {
  /** Whether the device currently has a validated network path. */
  readonly networkOnline: boolean
  /** Whether the target's integration connection can be refreshed (OAuth/STS) rather than replaced by a human. */
  readonly credentialRefreshable: boolean
}

const NETWORK_CODES = new Set([
  "ENOTFOUND",
  "EAI_AGAIN",
  "ENETUNREACH",
  "EHOSTUNREACH",
  "ENETDOWN",
  "ECONNRESET",
  "ECONNABORTED",
  "EPIPE",
  "UND_ERR_SOCKET",
  "UND_ERR_CONNECT_TIMEOUT",
])

// A model the account or the provider can no longer serve. Retrying cannot help until the catalog changes.
const MODEL_UNAVAILABLE_TEXT =
  /model(?:_| )?(?:not[_ ]?found|not[_ ]?supported|is not available|does not exist|has been retired|was retired)|no such model|invalid model|model_not_found|unknown model|not available in your (?:plan|region|country)/i

/** Session error types that only the session layer produces, mapped onto the taxonomy. */
const fromSessionType = (error: SessionError.Error): Recovery.FailureClass => {
  switch (error.type) {
    case "provider.free-limit":
    case "provider.budget-limit":
    case "provider.model-budget-limit":
    case "provider.go-limit":
    case "provider.chatgpt-limit":
    case "provider.chatgpt-workspace-limit":
    case "provider.go-access":
    case "provider.quota":
      return error.type === "provider.go-limit" || error.type === "provider.chatgpt-limit" ? "QUOTA_WINDOW_EXHAUSTED" : "BILLING_OR_HARD_QUOTA"
    case "provider.auth":
      return "AUTH_RECOVERABLE"
    case "provider.rate-limit":
      return "RATE_LIMIT_TRANSIENT"
    case "provider.timeout":
    case "provider.internal":
    case "provider.invalid-output":
    case "provider.transport":
      return "PROVIDER_OUTAGE"
    case "provider.no-route":
      return "MODEL_UNAVAILABLE"
    case "provider.unsupported-operation":
    case "provider.invalid-request":
    case "provider.content-filter":
    case "permission.rejected":
    case "tool.execution":
      return "INVALID_REQUEST_TERMINAL"
    default:
      return "PROVIDER_OUTAGE"
  }
}

/** The window a session-level quota refusal names, defaulting to the hard cap it actually is. */
const windowFromSession = (error: SessionError.Error): Recovery.LimitWindow => {
  if (error.type === "provider.go-limit") {
    const named = /OpenCode Go (\w+) usage limit/i.exec(error.message)?.[1]?.toLowerCase()
    if (named === "weekly") return "weekly"
    if (named === "daily") return "daily"
    if (named === "monthly") return "monthly"
    return "5h"
  }
  return "billing"
}

const actionFor = (
  failureClass: Recovery.FailureClass,
  input: { readonly retryAfterMs?: number | undefined; readonly context: Context },
): Recovery.RecoveryAction => {
  switch (failureClass) {
    case "RATE_LIMIT_TRANSIENT":
      // A long advertised wait is served by failing over instead of holding the session.
      return input.retryAfterMs !== undefined && input.retryAfterMs > 30_000 ? "failover" : "wait_then_retry"
    case "QUOTA_WINDOW_EXHAUSTED":
    case "BILLING_OR_HARD_QUOTA":
      return "failover"
    case "AUTH_RECOVERABLE":
      return input.context.credentialRefreshable ? "refresh_credential" : "await_user"
    case "AUTH_TERMINAL":
      return "await_user"
    case "PROVIDER_OUTAGE":
      return "failover"
    case "MODEL_UNAVAILABLE":
      return "failover"
    case "CONTEXT_EXHAUSTED":
      return "compact"
    case "NETWORK_TRANSIENT":
      return input.context.networkOnline ? "wait_then_retry" : "pause_offline"
    case "INVALID_REQUEST_TERMINAL":
      return "await_user"
  }
}

export interface ClassifyInput {
  /** The provider failure, when there is one. */
  readonly cause?: unknown
  /** The session-level error the runner already produced, when it produced one. */
  readonly error?: SessionError.Error | undefined
  readonly target?: Recovery.Target | undefined
  readonly context: Context
}

/**
 * Resolves a failure to exactly one taxonomy class plus the action to take. Status codes and structured evidence win;
 * text is only consulted when the failure carries neither, which is how a 401 stays an auth failure even when the body
 * also says "quota".
 */
export function classify(input: ClassifyInput): Recovery.ClassifiedFailure {
  const reason = input.cause instanceof AIError ? input.cause.reason : undefined
  const status = reason?.http?.status ?? input.error?.status
  const body = reason?.body ?? input.error?.response?.body ?? ""
  const message = reason?.message ?? input.error?.message ?? String(input.cause ?? "unknown provider failure")
  const text = `${message}\n${body}`

  const retryAfterMs =
    (reason && "retryAfterMs" in reason ? reason.retryAfterMs : undefined) ?? input.error?.retryAfterMs
  const resetAtMs = reason && "resetAtMs" in reason ? reason.resetAtMs : undefined
  const limitWindow: Recovery.LimitWindow | undefined =
    reason && "limitWindow" in reason ? (reason.limitWindow as Recovery.LimitWindow | undefined) : undefined

  const finish = (
    failureClass: Recovery.FailureClass,
    extra: Partial<Recovery.ClassifiedFailure> = {},
  ): Recovery.ClassifiedFailure => ({
    failureClass,
    action: actionFor(failureClass, { retryAfterMs, context: input.context }),
    message,
    ...(status === undefined ? {} : { status }),
    ...(input.target === undefined ? {} : { target: input.target }),
    ...(retryAfterMs === undefined ? {} : { retryAfterMs }),
    ...(resetAtMs === undefined ? {} : { resetAtMs }),
    ...(limitWindow === undefined ? {} : { limitWindow }),
    credentialRefreshable: input.context.credentialRefreshable,
    ...extra,
  })

  // Offline first: while the device has no path, every failure is a network failure and attempts must not be burned.
  if (!input.context.networkOnline && reason?._tag !== "InvalidRequest" && reason?._tag !== "ContentPolicy")
    return finish("NETWORK_TRANSIENT")

  if (reason) {
    switch (reason._tag) {
      case "RateLimit":
        return finish("RATE_LIMIT_TRANSIENT")
      case "QuotaExceeded":
        return finish(limitWindow === "billing" ? "BILLING_OR_HARD_QUOTA" : "QUOTA_WINDOW_EXHAUSTED")
      case "Authentication":
        return finish(input.context.credentialRefreshable ? "AUTH_RECOVERABLE" : "AUTH_TERMINAL")
      case "ContentPolicy":
        return finish("INVALID_REQUEST_TERMINAL")
      case "InvalidRequest":
        if (reason.classification === "context-overflow") return finish("CONTEXT_EXHAUSTED")
        if (MODEL_UNAVAILABLE_TEXT.test(text)) return finish("MODEL_UNAVAILABLE")
        return finish("INVALID_REQUEST_TERMINAL")
      case "ProviderInternal":
        return finish("PROVIDER_OUTAGE")
      case "UnsupportedOperation":
        return finish("MODEL_UNAVAILABLE")
      case "InvalidProviderOutput":
        return finish("PROVIDER_OUTAGE")
      case "Transport": {
        if (reason.code !== undefined && NETWORK_CODES.has(reason.code)) return finish("NETWORK_TRANSIENT")
        if (reason.code === "Timeout" || reason.operation === "read") return finish("PROVIDER_OUTAGE")
        return finish("NETWORK_TRANSIENT")
      }
      case "Timeout":
        return finish("PROVIDER_OUTAGE")
      case "UnknownProvider":
        return finish("PROVIDER_OUTAGE")
    }
  }

  if (input.error) {
    const failureClass = fromSessionType(input.error)
    return finish(failureClass, {
      ...(failureClass === "QUOTA_WINDOW_EXHAUSTED" ? { limitWindow: windowFromSession(input.error) } : {}),
    })
  }

  return finish("PROVIDER_OUTAGE", { heuristic: true })
}

/** Whether a class is worth retrying against the same target at all. */
export const retryableOnSameTarget = (failureClass: Recovery.FailureClass) =>
  failureClass === "RATE_LIMIT_TRANSIENT" || failureClass === "PROVIDER_OUTAGE"

/** Whether the class means "this target is dead for a while", so its cooldown is persisted. */
export const persistsCooldown = (failureClass: Recovery.FailureClass) =>
  failureClass !== "NETWORK_TRANSIENT" && failureClass !== "INVALID_REQUEST_TERMINAL"
