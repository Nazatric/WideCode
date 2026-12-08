package app.ocmobile.widecode.runtime

/**
 * Keeps a server that dies at startup from spinning the phone: at most [maxRestartsInWindow] restarts inside
 * [windowMs], each with a growing pause, and after that the caller must stop and tell the user.
 *
 * Pure Kotlin with an injected clock, so the restart behaviour is unit-tested without Android (`CrashLoopGuardTest`).
 */
class CrashLoopGuard(
    private val maxRestartsInWindow: Int = 3,
    private val windowMs: Long = 60_000,
    private val backoffStepMs: Long = 5_000,
    private val maxBackoffMs: Long = 60_000,
) {
    private val crashes = ArrayDeque<Long>()

    sealed interface Decision {
        /** Start again after [delayMs]. */
        data class Restart(val delayMs: Long) : Decision

        /** Stop trying; the user has to act. */
        data class GiveUp(val crashesInWindow: Int, val reason: String) : Decision
    }

    /** Records one crash at [nowMs] and says whether another start is allowed. */
    fun recordCrash(nowMs: Long): Decision {
        crashes.addLast(nowMs)
        while (crashes.isNotEmpty() && nowMs - crashes.first() > windowMs) crashes.removeFirst()
        if (crashes.size > maxRestartsInWindow) {
            return Decision.GiveUp(
                crashesInWindow = crashes.size,
                reason = "The server stopped \$${crashes.size} times in ${windowMs / 1000}s",
            )
        }
        val step = (crashes.size - 1).coerceAtLeast(0)
        val delay = (backoffStepMs shl step.coerceAtMost(4)).coerceAtMost(maxBackoffMs)
        return Decision.Restart(delay)
    }

    /** Called when the server has been healthy for a while, so old crashes stop counting. */
    fun reset() = crashes.clear()

    val crashesInWindow: Int get() = crashes.size
}
