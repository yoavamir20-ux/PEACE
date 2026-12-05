package com.yoav.zenlock.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.yoav.zenlock.data.LockManager
import java.lang.ref.WeakReference

class LockNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn ?: return
        if (!LockManager.isLocked(this)) return
        if (!notification.isClearable) return
        if (shouldKeepNotification(notification)) return

        try {
            cancelNotification(notification.key)
        } catch (_: Exception) {
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instanceRef = WeakReference(this)
        if (LockManager.isLocked(this)) {
            purgeBlockedNotifications()
        }
    }

    override fun onListenerDisconnected() {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onListenerDisconnected()
    }

    private fun shouldKeepNotification(sbn: StatusBarNotification): Boolean {
        val pkg = sbn.packageName ?: return false
        if (pkg == packageName) return true
        if (LockManager.isCallNotificationPackage(pkg)) return true
        if (LockManager.isEmergencyAlertPackage(pkg)) return true
        if (isSpotifyMediaNotification(sbn)) return true
        return false
    }

    private fun isSpotifyMediaNotification(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName != "com.spotify.music") return false
        if (sbn.isOngoing) return true
        val n = sbn.notification ?: return false
        return n.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true ||
            n.category == Notification.CATEGORY_TRANSPORT
    }

    fun purgeBlockedNotifications() {
        try {
            val active = activeNotifications ?: return
            for (sbn in active) {
                if (!sbn.isClearable) continue
                if (shouldKeepNotification(sbn)) continue
                cancelNotification(sbn.key)
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<LockNotificationListener>? = null

        fun requestPurge() {
            instanceRef?.get()?.purgeBlockedNotifications()
        }
    }
}
