package io.github.csn8079.gnssbridge.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import io.github.csn8079.gnssbridge.MainActivity
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.receiver.ReceiverService
import io.github.csn8079.gnssbridge.sender.SenderService

/** Intent actions understood by both services. */
object Actions {
    const val START = "io.github.csn8079.gnssbridge.action.START"
    const val STOP = "io.github.csn8079.gnssbridge.action.STOP"

    /** Ask a running service to re-check things that may have changed while the app was in the background. */
    const val REFRESH = "io.github.csn8079.gnssbridge.action.REFRESH"
}

/** The two ongoing notifications and their channels. */
object Notifications {
    const val CHANNEL_SERVICE = "service"
    const val ID_SENDER = 1001
    const val ID_RECEIVER = 1002

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, context.getString(R.string.notif_channel_service), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
    }

    fun sender(context: Context, text: String): Notification =
        build(context, ID_SENDER, context.getString(R.string.notif_sender_title), text, SenderService::class.java)

    fun receiver(context: Context, text: String): Notification =
        build(context, ID_RECEIVER, context.getString(R.string.notif_receiver_title), text, ReceiverService::class.java)

    /**
     * Whether the status notification [id] is on screen. Null when the system will not show it
     * anyway, because the user switched notifications off for the app or for its channel.
     *
     * The roles' services ask this every tick: some systems clear even an ongoing notification
     * for the user, and the notification is the only sign outside the app that a role is running.
     * A dismissal by the user is different and is answered by stopping the role, see [build].
     */
    fun isShown(context: Context, id: Int): Boolean? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        if (!manager.areNotificationsEnabled()) return null
        if (manager.getNotificationChannel(CHANNEL_SERVICE)?.importance == NotificationManager.IMPORTANCE_NONE) return null
        return manager.activeNotifications.any { it.id == id }
    }

    private fun build(context: Context, id: Int, title: String, text: String, service: Class<*>): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags,
        )
        val stop = Intent(context, service).setAction(Actions.STOP)
        // Swiping the notification away is how many people switch something off. On systems that
        // let them do that to an ongoing notification it would otherwise come straight back, the
        // service never having been told; so a dismissal stops the role, like the button does.
        val dismissed = PendingIntent.getService(context, id + 1, stop, flags)
        return Notification.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_gnss)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setDeleteIntent(dismissed)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_stat_stop),
                    context.getString(R.string.action_stop),
                    PendingIntent.getService(context, id, stop, flags),
                ).build(),
            )
            .build()
    }
}
