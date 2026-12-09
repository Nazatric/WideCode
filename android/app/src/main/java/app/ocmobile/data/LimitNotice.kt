package app.ocmobile.data

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import app.ocmobile.Graph
import app.ocmobile.I18n
import app.ocmobile.MainActivity

/**
 * The instant the allowance runs out.
 *
 * A used-up free tier is not an error the model can explain: the turn simply stops, and if the phone is in a pocket the
 * person finds out minutes later. This posts one high-priority notification, named after the model, whose tap opens the
 * chat at the message that stopped — so "switch or resume" is one tap from the shade, whether or not auto-switch did the
 * job behind the scenes.
 *
 * Auto-switch does not silence it: after an automatic switch the notification says which model took over, because a
 * conversation that silently changed model is worse than one that stopped.
 */
object LimitNotice {
    private const val CHANNEL = "limits-top"

    private fun channel(ctx: Context): NotificationManager? = runCatching {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return null
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannelCompat.high(ctx))
        nm
    }.getOrNull()

    /**
     * @param model the model that ran out, as the person knows it
     * @param switchedTo the model that took over, when auto-switch found one
     */
    fun show(ctx: Context, sessionID: String?, model: String, switchedTo: String? = null) {
        val nm = channel(ctx) ?: return
        val title = if (switchedTo == null) "$model reached its usage limit" else "$model ran out — now on $switchedTo"
        val text = if (switchedTo == null) "Tap to switch or resume" else "Tap to see the chat, or switch back in Settings → Models"
        val open = PendingIntent.getActivity(
            ctx,
            (sessionID ?: "limit").hashCode(),
            Intent(ctx, MainActivity::class.java)
                .putExtra("session", sessionID)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(app.ocmobile.R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText("$title. $text."))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_ALARM)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify((sessionID ?: "limit").hashCode(), notification) }
    }

    fun clear(ctx: Context, sessionID: String?) {
        runCatching { channel(ctx)?.cancel((sessionID ?: "limit").hashCode()) }
    }

    /** "Auto-switch" in Settings: on, a used-up model is replaced and the message resent; off, the person decides. */
    fun autoSwitch(): Boolean = Graph.prefs.autoSwitch

    private object NotificationChannelCompat {
        fun high(ctx: Context) = android.app.NotificationChannel(
            CHANNEL,
            I18n.t("Model limits"),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = I18n.t("A model ran out of its allowance")
            enableVibration(true)
        }
    }
}
