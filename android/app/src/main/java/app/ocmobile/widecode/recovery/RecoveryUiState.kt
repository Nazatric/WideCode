package app.ocmobile.widecode.recovery

/** One row of the provider health list, as the banner and the settings screen render it. */
data class RecoveryTargetStatus(
    val targetKey: String,
    val circuitState: String = "CLOSED",
    val consecutiveFailures: Int = 0,
    val cooldownUntilMs: Long? = null,
    val lastFailureClass: String? = null,
    val lastErrorSummary: String? = null,
) {
    val label: String get() = targetKey.substringBeforeLast(':').replace('/', ' ')

    fun coolingDownAt(nowMs: Long): Boolean = cooldownUntilMs != null && cooldownUntilMs > nowMs

    fun stateLabel(nowMs: Long): String = when {
        circuitState == "OPEN" && coolingDownAt(nowMs) -> "Cooling down"
        circuitState == "OPEN" -> "Open"
        circuitState == "HALF_OPEN" -> "Probing"
        else -> "Healthy"
    }
}

/** What the status banner is currently saying. */
enum class RecoveryBanner {
    NONE,
    RETRYING,
    SWITCHED,
    OFFLINE_PAUSED,
    NEEDS_USER,
    EXHAUSTED,
}

/**
 * Everything the app knows about recovery, folded from two independent sources: the health/policy fetch on open, and
 * the `recovery.*` events that arrive while a step runs. Folding is a pure function so the stream can be replayed in a
 * unit test (`RecoveryFoldTest`) without a server.
 */
data class RecoveryUiState(
    val online: Boolean = true,
    val metered: Boolean? = null,
    val policy: RecoveryPolicy? = null,
    val targets: List<RecoveryTargetStatus> = emptyList(),
    val banner: RecoveryBanner = RecoveryBanner.NONE,
    val headline: String? = null,
    val detail: String? = null,
    val activeTargetKey: String? = null,
    val pausedSessions: List<String> = emptyList(),
    val needsUserSession: String? = null,
    val lastEventAtMs: Long = 0,
) {
    val isRecovering: Boolean
        get() = banner == RecoveryBanner.RETRYING || banner == RecoveryBanner.SWITCHED

    /** Whether the banner must be on screen at all. */
    val showsBanner: Boolean
        get() = banner != RecoveryBanner.NONE

    /** Sessions that can be resumed by hand right now (paused offline, or parked for the user). */
    val resumableSessions: List<String>
        get() = pausedSessions.distinct()

    /** A human action (sign in, replace a key, add credit) is required for this step. */
    val awaitsHuman: Boolean
        get() = banner == RecoveryBanner.NEEDS_USER
}

/** Folds one health response into the state; the banner is left alone because it describes the last failure. */
fun RecoveryUiState.applyHealth(health: HealthResponse, nowMs: Long): RecoveryUiState = copy(
    online = health.online,
    metered = health.metered,
    targets = health.targets
        .map {
            RecoveryTargetStatus(
                targetKey = it.targetKey,
                circuitState = it.circuitState,
                consecutiveFailures = it.consecutiveFailures,
                cooldownUntilMs = it.cooldownUntilMs,
                lastFailureClass = it.lastFailureClass,
                lastErrorSummary = it.lastErrorSummary,
            )
        }
        .sortedBy { it.targetKey },
    lastEventAtMs = maxOf(lastEventAtMs, nowMs),
)

/** Folds the policy the server resolved. */
fun RecoveryUiState.applyPolicy(policy: RecoveryPolicy): RecoveryUiState = copy(policy = policy)

/** Folds what `ConnectivityManager` told the app. Losing the connection is itself a banner-worthy state. */
fun RecoveryUiState.applyNetwork(online: Boolean, metered: Boolean?): RecoveryUiState {
    val next = copy(online = online, metered = if (online) metered else null)
    return when {
        !online && next.banner == RecoveryBanner.NONE -> next.copy(
            banner = RecoveryBanner.OFFLINE_PAUSED,
            headline = "Waiting for a connection",
            detail = "Recovery is paused; no attempts are being spent.",
        )
        online && next.banner == RecoveryBanner.OFFLINE_PAUSED -> next.copy(
            banner = RecoveryBanner.NONE,
            headline = null,
            detail = null,
        )
        else -> next
    }
}

/**
 * Folds one `recovery.*` event.
 *
 * The rules the app relies on:
 *  - `retry_scheduled` never clears a `needs_user` banner (a human action is still outstanding).
 *  - `paused_offline` records the session so the banner can offer "Resume now" once the device reconnects.
 *  - `resolved` clears the banner and the pause list, because the step continued.
 *  - `exhausted` is terminal for the step and stays until the user acts.
 */
fun RecoveryUiState.reduce(event: RecoveryEvent, nowMs: Long): RecoveryUiState {
    val base = copy(lastEventAtMs = maxOf(lastEventAtMs, nowMs))
    val targetLabel = event.target?.label ?: event.target?.key
    return when (event.type) {
        RecoveryEvent.RETRY_SCHEDULED -> {
            if (base.banner == RecoveryBanner.NEEDS_USER) base else base.copy(
                banner = RecoveryBanner.RETRYING,
                headline = "${FailureClasses.label(event.failureClass)}${targetLabel?.let { " · $it" } ?: ""}",
                detail = event.reason ?: event.message,
                activeTargetKey = event.target?.key ?: base.activeTargetKey,
            )
        }

        RecoveryEvent.MODEL_SWITCHED -> base.copy(
            banner = RecoveryBanner.SWITCHED,
            headline = "Switched to ${targetLabel ?: "another model"}",
            detail = event.message ?: event.from?.label?.let { "from $it" },
            activeTargetKey = event.target?.key,
        )

        RecoveryEvent.AUTH_REQUIRED -> base.copy(
            banner = RecoveryBanner.NEEDS_USER,
            headline = "Sign-in required${event.integrationID?.let { " · $it" } ?: ""}",
            detail = event.message ?: "Open Settings → Accounts and reconnect this provider.",
            activeTargetKey = event.target?.key ?: base.activeTargetKey,
            needsUserSession = event.sessionID,
            pausedSessions = listOfNotNull(event.sessionID) + base.pausedSessions,
        )

        RecoveryEvent.PAUSED_OFFLINE -> base.copy(
            online = false,
            banner = RecoveryBanner.OFFLINE_PAUSED,
            headline = "Waiting for a connection",
            detail = event.message ?: "The device is offline; attempts are paused, not spent.",
            pausedSessions = listOfNotNull(event.sessionID) + base.pausedSessions,
        )

        RecoveryEvent.EXHAUSTED -> base.copy(
            banner = RecoveryBanner.EXHAUSTED,
            headline = "No model could finish this step",
            detail = event.message ?: "Every authorized target is cooling down or out of quota.",
            pausedSessions = listOfNotNull(event.sessionID) + base.pausedSessions,
        )

        RecoveryEvent.RESOLVED -> base.copy(
            banner = RecoveryBanner.NONE,
            headline = null,
            detail = null,
            activeTargetKey = event.target?.key,
            pausedSessions = base.pausedSessions - setOfNotNull(event.sessionID),
            needsUserSession = if (event.sessionID == base.needsUserSession) null else base.needsUserSession,
        )

        else -> base
    }
}

/** Dismisses the banner without touching the underlying health data. */
fun RecoveryUiState.dismissBanner(): RecoveryUiState = copy(
    banner = RecoveryBanner.NONE,
    headline = null,
    detail = null,
)

/** Adds a session to the paused list after the user asked to resume it on the server. */
fun RecoveryUiState.markResumed(sessionID: String): RecoveryUiState = copy(
    pausedSessions = pausedSessions - sessionID,
    banner = if (pausedSessions.size <= 1) RecoveryBanner.NONE else banner,
    headline = if (pausedSessions.size <= 1) null else headline,
    detail = if (pausedSessions.size <= 1) null else detail,
)

/** One-line description of the health list for the settings screen header. */
fun RecoveryUiState.healthSummary(nowMs: Long): String {
    if (targets.isEmpty()) return "No provider has failed yet."
    val open = targets.filter { it.circuitState == "OPEN" }
    val cooling = open.count { it.coolingDownAt(nowMs) }
    return when {
        open.isEmpty() -> "${targets.size} targets tracked, all healthy."
        cooling == 0 -> "${open.size} of ${targets.size} targets in an open circuit."
        else -> "${cooling} of ${targets.size} targets cooling down."
    }
}
