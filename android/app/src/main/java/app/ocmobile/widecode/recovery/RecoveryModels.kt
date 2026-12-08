package app.ocmobile.widecode.recovery

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Wire models for WideCode's recovery API (`/api/recovery/*`), mirroring
 * `engine/packages/schema/src/recovery.ts` and `engine/packages/protocol/src/groups/recovery.ts`.
 *
 * The enum-valued fields stay `String` on the wire so an engine newer than the app can add a failure class, action, or
 * phase without making the app fail to decode a response.
 */

/** WideCode's failure taxonomy: exactly one class per provider failure. */
object FailureClasses {
    const val RATE_LIMIT_TRANSIENT = "RATE_LIMIT_TRANSIENT"
    const val QUOTA_WINDOW_EXHAUSTED = "QUOTA_WINDOW_EXHAUSTED"
    const val BILLING_OR_HARD_QUOTA = "BILLING_OR_HARD_QUOTA"
    const val AUTH_RECOVERABLE = "AUTH_RECOVERABLE"
    const val AUTH_TERMINAL = "AUTH_TERMINAL"
    const val PROVIDER_OUTAGE = "PROVIDER_OUTAGE"
    const val MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE"
    const val CONTEXT_EXHAUSTED = "CONTEXT_EXHAUSTED"
    const val NETWORK_TRANSIENT = "NETWORK_TRANSIENT"
    const val INVALID_REQUEST_TERMINAL = "INVALID_REQUEST_TERMINAL"

    /** Short, human wording for a class; the UI never shows the raw constant. */
    fun label(raw: String?): String = when (raw) {
        RATE_LIMIT_TRANSIENT -> "Rate limited"
        QUOTA_WINDOW_EXHAUSTED -> "Usage window reached"
        BILLING_OR_HARD_QUOTA -> "Billing limit"
        AUTH_RECOVERABLE -> "Session expired"
        AUTH_TERMINAL -> "Sign-in required"
        PROVIDER_OUTAGE -> "Provider unavailable"
        MODEL_UNAVAILABLE -> "Model unavailable"
        CONTEXT_EXHAUSTED -> "Context full"
        NETWORK_TRANSIENT -> "No connection"
        INVALID_REQUEST_TERMINAL -> "Request rejected"
        else -> "Recovering"
    }

    /** Classes only a human can clear: the banner offers "Fix sign-in" instead of "Retry". */
    fun needsUser(raw: String?): Boolean = raw == AUTH_TERMINAL || raw == BILLING_OR_HARD_QUOTA
}

@Serializable
data class RecoveryTarget(
    val providerID: String,
    val modelID: String,
    val accountID: String? = null,
) {
    /** Same identity the engine uses in the health registry. */
    val key: String get() = "$providerID/$modelID:${accountID ?: ""}"
    val label: String get() = if (accountID.isNullOrBlank()) "$providerID / $modelID" else "$providerID / $modelID ($accountID)"
}

@Serializable
data class FallbackTarget(
    val providerID: String,
    val modelID: String,
    val accountID: String? = null,
    val priority: Int? = null,
)

@Serializable
data class MaxAttemptsPerTarget(
    val rateLimit: Int? = null,
    val outage: Int? = null,
    val network: Int? = null,
    val auth: Int? = null,
)

@Serializable
data class CircuitBreakerPolicy(
    val failureThreshold: Int? = null,
    val openDurationMs: Long? = null,
    val halfOpenMaxProbes: Int? = null,
)

/**
 * The recovery policy, exactly as `GET/PUT /api/recovery/policy` speaks it. Every field is optional; the server
 * resolves defaults, so the app can send only what the user changed.
 */
@Serializable
data class RecoveryPolicy(
    val enabled: Boolean? = null,
    val fallbackChains: Map<String, List<FallbackTarget>>? = null,
    val fastFallbackThresholdMs: Long? = null,
    val maxAttemptsPerTarget: MaxAttemptsPerTarget? = null,
    val maxElapsedMsPerStep: Long? = null,
    val circuitBreaker: CircuitBreakerPolicy? = null,
    val autoResumeOnRestartTtlMs: Long? = null,
    val preferLocalOnOffline: Boolean? = null,
    val pinFallbackForSession: Boolean? = null,
    val chunkTimeoutMs: Long? = null,
)

@Serializable
data class ProviderHealthSnapshot(
    val targetKey: String,
    val circuitState: String = "CLOSED",
    val consecutiveFailures: Int = 0,
    val cooldownUntilMs: Long? = null,
    val lastFailureClass: String? = null,
    val lastErrorSummary: String? = null,
    val updatedAtMs: Long = 0,
)

@Serializable
data class HealthResponse(
    val online: Boolean = true,
    val metered: Boolean? = null,
    val targets: List<ProviderHealthSnapshot> = emptyList(),
)

@Serializable
data class NetworkStatePayload(
    val online: Boolean,
    val metered: Boolean? = null,
)

@Serializable
data class NetworkStateResponse(
    val online: Boolean,
    val metered: Boolean? = null,
    val paused: Boolean = false,
)

@Serializable
data class HealthResetPayload(
    val targetKey: String? = null,
)

/**
 * One `recovery.*` event from the session event stream. The six event types share a base and add their own fields, so
 * a single flat model decodes all of them and `RecoveryUiState.reduce` decides what each type means.
 */
@Serializable
data class RecoveryEvent(
    val type: String,
    val sessionID: String? = null,
    val stepID: String? = null,
    val target: RecoveryTarget? = null,
    val failureClass: String? = null,
    val message: String? = null,
    val attempt: Int? = null,
    val wakeAtMs: Long? = null,
    val reason: String? = null,
    val from: RecoveryTarget? = null,
    val credentialID: String? = null,
    val integrationID: String? = null,
) {
    companion object {
        const val RETRY_SCHEDULED = "recovery.retry_scheduled"
        const val MODEL_SWITCHED = "recovery.model_switched"
        const val AUTH_REQUIRED = "recovery.auth_required"
        const val PAUSED_OFFLINE = "recovery.paused_offline"
        const val EXHAUSTED = "recovery.exhausted"
        const val RESOLVED = "recovery.resolved"

        val types: Set<String> = setOf(
            RETRY_SCHEDULED,
            MODEL_SWITCHED,
            AUTH_REQUIRED,
            PAUSED_OFFLINE,
            EXHAUSTED,
            RESOLVED,
        )

        fun isRecovery(type: String): Boolean = type in types
    }
}

/** JSON used for both directions of the recovery API, and for stream events. */
val RecoveryJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
    isLenient = false
}

/** The engine wraps some payloads in `{ "data": ... }`; the recovery routes answer the payload directly. */
@Serializable
data class RecoveryEnvelope<T>(val data: T)

/** A non-2xx answer from the local server. */
class RecoveryHttpException(val status: Int, body: String) :
    java.io.IOException("recovery request failed: HTTP $status${if (body.isBlank()) "" else " — ${body.take(300)}"}")

/** Placeholder marker used by settings UI for "no explicit chain". */
val DEFAULT_CHAIN_KEY = "*"
