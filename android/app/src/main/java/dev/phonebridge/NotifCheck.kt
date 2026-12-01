package dev.phonebridge

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context

object NotificationManagerCompatCheck {
    fun enabled(c: Context): Boolean = try {
        c.getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(ComponentName(c, NotifListener::class.java))
    } catch (_: Exception) { false }
}
