package app.ocmobile.widecode.recovery

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Holds [RecoveryUiState] and is the only place that talks to [RecoveryApi].
 *
 * Everything here is failure-tolerant: the app must not crash or block a chat because the recovery endpoints were not
 * reachable (an engine older than the app, a server still starting). Each mutating call reports success so the UI can
 * show a quiet toast instead of an exception.
 */
class RecoveryRepository(
    private val api: RecoveryApi,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val mutable = MutableStateFlow(RecoveryUiState())
    val state: StateFlow<RecoveryUiState> = mutable.asStateFlow()

    /** Called with `wakeAtMs` whenever the engine schedules a retry, so the app can arrange a background wake. */
    @Volatile
    var onRetryScheduled: ((wakeAtMs: Long) -> Unit)? = null

    /** Folds one raw stream line; returns true when the line was a recovery event. */
    fun onLine(line: String): Boolean {
        val event = RecoveryEventParser.parse(line) ?: return false
        onEvent(event)
        return true
    }

    /** Folds a decoded event into the state. */
    fun onEvent(event: RecoveryEvent) {
        mutable.update { it.reduce(event, now()) }
        if (event.type == RecoveryEvent.RETRY_SCHEDULED && event.wakeAtMs != null) {
            onRetryScheduled?.invoke(event.wakeAtMs)
        }
    }

    /** Folds a health response; leaves the banner alone. */
    fun onHealth(health: HealthResponse) {
        mutable.update { it.applyHealth(health, now()) }
    }

    fun onPolicy(policy: RecoveryPolicy) {
        mutable.update { it.applyPolicy(policy) }
    }

    fun onNetwork(online: Boolean, metered: Boolean?) {
        mutable.update { it.applyNetwork(online, metered) }
    }

    /** Re-reads health and policy. Returns false when the engine could not be reached. */
    suspend fun refresh(): Boolean {
        val health = runCatching { api.health() }.getOrNull() ?: return false
        onHealth(health)
        runCatching { api.policy() }.getOrNull()?.let(::onPolicy)
        return true
    }

    /** Reports connectivity to the engine and folds the answer. */
    suspend fun setNetwork(online: Boolean, metered: Boolean?): Boolean {
        onNetwork(online, metered)
        val response = runCatching { api.postNetworkState(online, metered) }.getOrNull() ?: return false
        onNetwork(response.online, response.metered)
        return true
    }

    /** Replaces the policy on the engine and folds the resolved answer. */
    suspend fun savePolicy(policy: RecoveryPolicy): Boolean {
        val resolved = runCatching { api.putPolicy(policy) }.getOrNull() ?: return false
        onPolicy(resolved)
        return true
    }

    /** Clears cooldowns; `null` resets every target. */
    suspend fun resetHealth(targetKey: String? = null): Boolean {
        val ok = runCatching { api.resetHealth(targetKey) }.isSuccess
        if (ok) runCatching { api.health() }.getOrNull()?.let(::onHealth)
        return ok
    }

    /** Resumes a step the engine paused for the user. */
    suspend fun resume(sessionID: String): Boolean {
        val ok = runCatching { api.resumeSession(sessionID) }.isSuccess
        if (ok) mutable.update { it.markResumed(sessionID) }
        return ok
    }

    /** Hides the banner until the next recovery event. */
    fun dismissBanner() {
        mutable.update { it.dismissBanner() }
    }
}
