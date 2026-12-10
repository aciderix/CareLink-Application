package com.example.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.example.MainActivity
import com.example.R
import com.example.data.PreferencesManager
import com.example.model.*

object CareLinkNotificationHelper {
    const val ONGOING = "carelink_status_v2"
    const val ALERTS = "carelink_signal_loss_v1"
    private const val LEGACY_ALERTS = "carelink_events_v2"
    const val NOTIFICATION_ID_ROOM_ONGOING = 1001
    const val NOTIFICATION_ID_MONITOR_ONGOING = 1002

    fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.deleteNotificationChannel(LEGACY_ALERTS)
            nm.createNotificationChannel(NotificationChannel(ONGOING, "État de la surveillance", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(ALERTS, "Perte de signal d’un résident", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Notification standard et discrète uniquement en cas de perte de signal d’une chambre"
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION).build())
                enableVibration(true)
            })
        }
    }

    private fun launch(context: Context, id: String? = null): PendingIntent = PendingIntent.getActivity(context,
        0, Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            id?.let { putExtra("selected_room_id", it) }
            data = android.net.Uri.parse("carelink://open/${id ?: "home"}")
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun ongoing(context: Context, title: String, body: String): Notification = NotificationCompat.Builder(context, ONGOING)
        .setSmallIcon(R.drawable.ic_stat_carelink).setContentTitle(title).setContentText(body)
        .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(launch(context))
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setCategory(NotificationCompat.CATEGORY_SERVICE).build()

    fun groupTag(roomId: String, kind: AlertEventType) = "carelink:$roomId:${kind.name}"

    fun cancelGroup(context: Context, roomId: String, kind: AlertEventType) =
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(groupTag(roomId, kind), 2000)

    /** Serialize pause persistence/cancellation with every notification, including in-flight callbacks. */
    @Synchronized fun setMonitoringPaused(context: Context, paused: Boolean) {
        PreferencesManager(context).isMonitoringPaused = paused
        if (paused) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.activeNotifications.filter { it.id == 2000 || it.id == 1003 }.forEach { nm.cancel(it.tag, it.id) }
        }
    }

    /**
     * Posts a normal, non-intrusive system notification only for resident signal loss
     * ([AlertEventType.DISCONNECTION]). Sound alerts and device events stay in the in-app journal
     * and badges without raising system notifications.
     */
    @Synchronized fun postGroup(context: Context, group: AlertGroup, pending: Set<String> = emptySet(), remind: Boolean = false) {
        if (group.eventType != AlertEventType.DISCONNECTION) {
            cancelGroup(context, group.roomId, group.eventType)
            return
        }
        val prefs = PreferencesManager(context)
        if (prefs.isMonitoringPaused || !group.needsAttention(pending)) {
            cancelGroup(context, group.roomId, group.eventType)
            return
        }
        val title = "Perte de signal · ${group.roomName}"
        val body = "Connexion interrompue" + if (group.occurrences > 1) " · ${group.occurrences} occurrences" else ""
        val n = NotificationCompat.Builder(context, ALERTS).setSmallIcon(R.drawable.ic_stat_carelink)
            .setContentTitle(title).setContentText(body)
            .setContentIntent(launch(context, group.roomId))
            .setAutoCancel(true).setOngoing(false)
            .setOnlyAlertOnce(!remind).setSilent(!prefs.isSoundAlertEnabled)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT).setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (Build.VERSION.SDK_INT < 26) {
            n.setVibrate(if (prefs.isVibrationAlertEnabled) longArrayOf(0, 220) else longArrayOf(0))
        }
        runCatching { (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(groupTag(group.roomId, group.eventType), 2000, n.build()) }
    }

    fun cancel(context: Context, id: String) = (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id, 2000)

    fun readiness(context: Context): List<String> {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return buildList {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) add("Notifications non autorisées")
            if (Build.VERSION.SDK_INT >= 26) {
                val channel = nm.getNotificationChannel(ALERTS)
                if (channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE) add("Canal de perte de signal désactivé")
            }
        }
    }

    @Synchronized fun restartReminder(context: Context) {
        val prefs = PreferencesManager(context)
        if (prefs.role == DeviceRole.MONITOR_UNIT && prefs.isMonitoringPaused) return
        createNotificationChannels(context)
        val n = NotificationCompat.Builder(context, ALERTS).setSmallIcon(R.drawable.ic_stat_carelink)
            .setContentTitle("CareLink · reprise nécessaire").setContentText("Ouvrez l’application pour vérifier et reprendre la surveillance.")
            .setContentIntent(launch(context)).setAutoCancel(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
        runCatching { (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(1003, n) }
    }
}
