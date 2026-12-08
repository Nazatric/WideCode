package app.ocmobile.widecode.network

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.ocmobile.widecode.recovery.RecoveryRepository
import java.util.concurrent.TimeUnit

/**
 * Where the app keeps the pieces a background wake needs. The foreground UI owns the [RecoveryRepository]; it publishes
 * it here so a worker that Android starts in a fresh process can still refresh health instead of doing nothing.
 */
object RecoveryRuntime {
    @Volatile
    var repository: RecoveryRepository? = null

    /** Connectivity as last reported by [AndroidNetworkMonitor]; a worker has no monitor of its own. */
    @Volatile
    var connection: (() -> ConnectionSnapshot?)? = null

    fun isOnline(): Boolean = connection?.invoke()?.online ?: true
}

/**
 * Wakes recovery after a retry the engine scheduled (`recovery.retry_scheduled`'s `wakeAtMs`), or when the network
 * comes back, and asks the engine for fresh health.
 *
 * WorkManager rather than an alarm: it survives the app being killed (which is exactly the Android failure mode the
 * engine's durable recovery state exists for) and is subject to Doze like anything else, which is why the engine also
 * reconciles on boot (`Recovery.reconcileOnBoot`).
 */
class RecoveryWakeWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    companion object {
        const val WORK_NAME = "widecode-recovery-wake"
        private const val OFFLINE_RECHECK_MS = 30_000L

        /** Schedules one wake after [delayMs], replacing any earlier one. */
        fun schedule(context: Context, delayMs: Long) {
            val request = OneTimeWorkRequestBuilder<RecoveryWakeWorker>()
                .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .addTag(WORK_NAME)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        }
    }

    override suspend fun doWork(): Result {
        val repository = RecoveryRuntime.repository ?: return Result.success()
        if (!RecoveryRuntime.isOnline()) {
            // Stay parked while offline: the engine also stops spending attempts, so nothing is lost.
            schedule(applicationContext, OFFLINE_RECHECK_MS)
            return Result.success()
        }
        val reachable = repository.refresh()
        repository.setNetwork(online = true, metered = RecoveryRuntime.connection?.invoke()?.metered)
        return if (reachable) Result.success() else Result.retry()
    }
}
