package app.ocmobile.widecode.recovery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import app.ocmobile.MainActivity
import app.ocmobile.R

/**
 * Notifications for the states a person must know about while the app is in the background: a provider needing a new
 * sign-in, and a step whose targets are all exhausted. Retrying or switching models stays silent — it is normal and
 * frequent, and the status banner covers it when the app is open.
 */
class RecoveryNotificationManager(private val context: Context) {
    companion object {
        private const val CHANNEL_ATTENTION = "recovery-attention"
        private const val CHANNEL_STATUS = "recovery-status"
        private const val ID_ATTENTION = 1001
        private const val ID_STATUS = 1002
    }

    private val manager = context.getSystemService(NotificationManager::class.java)

    fun ensureChannels() {
        if (manager.getNotificationChannel(CHANNEL_ATTENTION) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ATTENTION,
                    "Provider needs attention",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = "A provider rejected the sign-in or ran out of credit." },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_STATUS) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_STATUS, "Recovery status", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "A step paused while the device was offline." },
            )
        }
    }

    /** Sign-in expired or the account cannot pay: the user must act. */
    fun notifyAuthRequired(providerLabel: String, message: String?, sessionID: String?) {
        ensureChannels()
        val text = message ?: "Reconnect $providerLabel to continue where it stopped."
        manager.notify(ID_ATTENTION, build(CHANNEL_ATTENTION, "Sign-in required · $providerLabel", text, sessionID))
    }

    /** Every target is cooling down or out of quota; nothing more can happen on its own. */
    fun notifyExhausted(message: String?, sessionID: String?) {
        ensureChannels()
        val text = message ?: "Every authorized model is cooling down or out of quota."
        manager.notify(ID_ATTENTION, build(CHANNEL_ATTENTION, "A step could not continue", text, sessionID))
    }

    /** Offline pause: informational only, and cancelled as soon as the connection returns. */
    fun notifyPausedOffline(sessionID: String?) {
        ensureChannels()
        manager.notify(
            ID_STATUS,
            build(CHANNEL_STATUS, "Waiting for a connection", "Recovery is paused and will continue on reconnect.", sessionID),
        )
    }

    fun clear() {
        manager.cancel(ID_ATTENTION)
        manager.cancel(ID_STATUS)
    }

    private fun build(channel: String, title: String, text: String, sessionID: String?): Notification {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (sessionID != null) putExtra(EXTRA_SESSION_ID, sessionID)
        }
        val open = PendingIntent.getActivity(
            context,
            sessionID?.hashCode() ?: 0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
    }
}

const val EXTRA_SESSION_ID = "app.ocmobile.extra.SESSION_ID"
