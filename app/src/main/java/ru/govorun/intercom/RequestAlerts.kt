package ru.govorun.intercom

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import ru.govorun.core.Join

internal const val OPEN_REQUEST = "ru.govorun.intercom.OPEN_REQUEST"
internal fun Join.notificationKey() = "$room:$key:$ticket"

internal class RequestAlerts(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val posted = mutableSetOf<String>()

    fun allowed(): Boolean = manager.areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    fun update(requests: List<Join>, title: (String) -> String) {
        val pending = requests.map { it.notificationKey() }.toSet()
        for (key in posted - pending) {
            manager.cancel(key, 82)
            posted.remove(key)
        }
        if (!allowed()) return
        manager.createNotificationChannel(NotificationChannel(
            "join_requests", "Заявки в проекты", NotificationManager.IMPORTANCE_HIGH
        ))
        for (request in requests) {
            val key = request.notificationKey()
            if (!posted.add(key)) continue
            val open = Intent(context, MainActivity::class.java)
                .setAction(OPEN_REQUEST)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("joinRequest", key)
            val tap = PendingIntent.getActivity(context, key.hashCode(), open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = Notification.Builder(context, "join_requests")
                .setSmallIcon(R.drawable.mark)
                .setContentTitle("Новая заявка в «Говоруне»")
                .setContentText(request.name + " · " + title(request.room))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            runCatching { manager.notify(key, 82, notification) }.onFailure { posted.remove(key) }
        }
    }
}
